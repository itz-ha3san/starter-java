package edu.softwarelab.starter.messaging;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.beans.factory.DisposableBean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;

import edu.softwarelab.starter.domain.OutboxMessage;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient;
import edu.softwarelab.starter.service.S4RiskAssessmentService;

/**
 * Dispatches transactional outbox records to Kafka and the S4-RSK REST contract.
 *
 * <p>Kafka commands retain the existing serial dispatcher. S4 REST assessments
 * use a separate bounded worker pool because each call waits for a remote HTTP
 * response. Only as many S4 rows as there are available worker permits are
 * claimed, so a row does not spend its 30-second database lease waiting in a
 * local executor queue.
 *
 * <p>Delivery remains at-least-once. The stable outbox UUID is always reused as
 * S4's Idempotency-Key, including after process restarts and retries.
 */
@Component
public class OutboxDispatcher implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);
    private static final int MAX_S4_WORKER_CONCURRENCY = 16;

    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, MessageEnvelope> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final S4RiskAssessmentClient s4RiskAssessmentClient;
    private final S4RiskAssessmentService s4RiskAssessmentService;
    private final int batchSize;
    private final int kafkaSendTimeoutMs;
    private final int s4WorkerConcurrency;
    private final Semaphore s4WorkerPermits;
    private final ThreadPoolExecutor s4Executor;

    public OutboxDispatcher(
            OutboxRepository outboxRepository,
            KafkaTemplate<String, MessageEnvelope> kafkaTemplate,
            ObjectMapper objectMapper,
            S4RiskAssessmentClient s4RiskAssessmentClient,
            S4RiskAssessmentService s4RiskAssessmentService,
            @Value("${s3.outbox.batch-size:25}") int batchSize,
            @Value("${s3.outbox.kafka-send-timeout-ms:12000}") int kafkaSendTimeoutMs,
            @Value("${s3.outbox.s4-worker-concurrency:8}") int s4WorkerConcurrency) {
        this.outboxRepository = outboxRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.s4RiskAssessmentClient = s4RiskAssessmentClient;
        this.s4RiskAssessmentService = s4RiskAssessmentService;
        this.batchSize = Math.max(1, Math.min(batchSize, 200));
        if (kafkaSendTimeoutMs < 1) {
            throw new IllegalArgumentException("Kafka outbox send timeout must be positive");
        }
        if (s4WorkerConcurrency < 1 || s4WorkerConcurrency > MAX_S4_WORKER_CONCURRENCY) {
            throw new IllegalArgumentException(
                    "S4 outbox worker concurrency must be between 1 and "
                            + MAX_S4_WORKER_CONCURRENCY);
        }
        this.kafkaSendTimeoutMs = kafkaSendTimeoutMs;
        this.s4WorkerConcurrency = s4WorkerConcurrency;
        this.s4WorkerPermits = new Semaphore(s4WorkerConcurrency);
        this.s4Executor = new ThreadPoolExecutor(
                s4WorkerConcurrency,
                s4WorkerConcurrency,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(s4WorkerConcurrency),
                s4ThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
        this.s4Executor.prestartAllCoreThreads();
    }

    /**
     * Kafka delivery remains serial and keeps its existing polling cadence.
     * S4 REST rows are excluded and handled by the bounded worker pool below.
     */
    @Scheduled(fixedDelayString = "${s3.outbox.poll-interval-ms:500}", scheduler = "outboxTaskScheduler")
    public void dispatch() {
        List<OutboxMessage> batch = outboxRepository.claimBatchExcludingTopic(
                batchSize, S4RiskAssessmentClient.OUTBOX_TOPIC);
        for (OutboxMessage item : batch) {
            dispatchKafkaMessage(item);
        }
    }

    /**
     * Polls S4 REST rows independently from Kafka. The semaphore reserves a
     * worker slot before claiming a row; this prevents leased rows accumulating
     * in an in-memory queue while the remote S4 service is slow.
     */
    @Scheduled(fixedDelayString = "${s3.outbox.s4-poll-interval-ms:50}", scheduler = "s4OutboxTaskScheduler")
    public void dispatchS4() {
        int reservedSlots = reserveS4WorkerSlots();
        if (reservedSlots == 0) {
            return;
        }

        final List<OutboxMessage> batch;
        try {
            batch = outboxRepository.claimBatchForTopic(
                    reservedSlots, S4RiskAssessmentClient.OUTBOX_TOPIC);
        } catch (RuntimeException ex) {
            s4WorkerPermits.release(reservedSlots);
            log.error("outbox_dispatch target=S4-REST result=claim_failed reserved_slots={}",
                    reservedSlots, ex);
            return;
        }

        if (batch == null || batch.isEmpty()) {
            s4WorkerPermits.release(reservedSlots);
            return;
        }

        // A poll may find fewer rows than the number of permits reserved.
        int unusedSlots = reservedSlots - batch.size();
        if (unusedSlots > 0) {
            s4WorkerPermits.release(unusedSlots);
        }

        for (OutboxMessage item : batch) {
            try {
                s4Executor.execute(() -> dispatchS4Message(item));
            } catch (RejectedExecutionException ex) {
                markS4DispatchFailed(item, ex);
                log.error("outbox_dispatch target=S4-REST result=executor_rejected message_id={}",
                        item.id(), ex);
                s4WorkerPermits.release();
            }
        }
    }

    private int reserveS4WorkerSlots() {
        int maximumToReserve = Math.min(batchSize, s4WorkerConcurrency);
        int reserved = 0;
        while (reserved < maximumToReserve && s4WorkerPermits.tryAcquire()) {
            reserved++;
        }
        return reserved;
    }

    private void dispatchS4Message(OutboxMessage item) {
        String correlationId = item.messageKey() == null || item.messageKey().isBlank()
                ? "-" : item.messageKey();
        try {
            log.info("outbox_dispatch target=S4-REST attempt={} message_id={} correlation_id={}",
                    item.attempts(), item.id(), correlationId);

            // The outbox row ID is a durable stable UUID used as S4's
            // Idempotency-Key. message_key carries the originating correlation ID.
            // Start the response-timeout clock before any work that can fail,
            // including payload deserialization, so a permanently malformed
            // payload is still visible to the risk-assessment timeout sweep.
            if (!outboxRepository.markDispatchStarted(item.id(), item.attempts())) {
                log.warn("outbox_dispatch skipped_stale_lease message_id={} attempt={}",
                        item.id(), item.attempts());
                return;
            }

            S4RiskAssessmentClient.RiskAssessmentRequest request =
                    objectMapper.readValue(item.payload(),
                            S4RiskAssessmentClient.RiskAssessmentRequest.class);

            S4RiskAssessmentClient.RiskAssessment assessment =
                    s4RiskAssessmentClient.assess(request, item.id(), item.messageKey());
            if (assessment == null
                    || !request.transaction_id().equals(assessment.transactionId())) {
                throw new IllegalStateException(
                        "S4 response transaction_id does not match request");
            }

            s4RiskAssessmentService.applyInitialAssessment(assessment);
            if (!outboxRepository.markPublished(item.id(), item.attempts())) {
                log.warn("outbox_dispatch skipped_stale_completion message_id={} target=S4-REST attempt={}",
                        item.id(), item.attempts());
                return;
            }
            log.info("outbox_dispatch result=published message_id={} target=S4-REST attempt={}",
                    item.id(), item.attempts());
        } catch (Exception ex) {
            markS4DispatchFailed(item, ex);
            log.error("outbox_dispatch result=failed message_id={} target=S4-REST "
                            + "attempt={} correlation_id={}",
                    item.id(), item.attempts(), correlationId, ex);
        } finally {
            s4WorkerPermits.release();
        }
    }

    private void markS4DispatchFailed(OutboxMessage item, Exception failure) {
        try {
            if (!outboxRepository.markFailed(item.id(), failure.toString(), item.attempts())) {
                log.warn("outbox_dispatch skipped_stale_failure message_id={} target=S4-REST attempt={}",
                        item.id(), item.attempts());
            }
        } catch (RuntimeException persistenceFailure) {
            log.error("outbox_dispatch could_not_mark_failed message_id={} target=S4-REST",
                    item.id(), persistenceFailure);
        }
    }

    private void dispatchKafkaMessage(OutboxMessage item) {
        String correlationId = "-";
        try {
            MessageEnvelope envelope =
                    objectMapper.readValue(item.payload(), MessageEnvelope.class);
            correlationId = envelope.getCorrelationId() == null
                    ? "-" : envelope.getCorrelationId().toString();
            log.info("outbox_dispatch target=KAFKA:{} attempt={} message_id={} correlation_id={}",
                    item.topic(), item.attempts(), item.id(), correlationId);
            kafkaTemplate.send(item.topic(), item.messageKey(), envelope)
                    .get(kafkaSendTimeoutMs, TimeUnit.MILLISECONDS);
            if (!outboxRepository.markPublished(item.id(), item.attempts())) {
                log.warn("outbox_dispatch skipped_stale_completion message_id={} target=KAFKA:{} attempt={}",
                        item.id(), item.topic(), item.attempts());
                return;
            }
            log.info("outbox_dispatch result=published message_id={} target=KAFKA:{} attempt={}",
                    item.id(), item.topic(), item.attempts());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            markKafkaDispatchFailed(item, ex, correlationId);
            log.error("outbox_dispatch result=interrupted message_id={} target=KAFKA:{} "
                            + "attempt={} correlation_id={}",
                    item.id(), item.topic(), item.attempts(), correlationId, ex);
        } catch (Exception ex) {
            markKafkaDispatchFailed(item, ex, correlationId);
            log.error("outbox_dispatch result=failed message_id={} target=KAFKA:{} "
                            + "attempt={} correlation_id={}",
                    item.id(), item.topic(), item.attempts(), correlationId, ex);
        }
    }

    private void markKafkaDispatchFailed(
            OutboxMessage item, Exception failure, String correlationId) {
        try {
            if (!outboxRepository.markFailed(item.id(), failure.toString(), item.attempts())) {
                log.warn("outbox_dispatch skipped_stale_failure message_id={} target=KAFKA:{} attempt={}",
                        item.id(), item.topic(), item.attempts());
            }
        } catch (RuntimeException persistenceFailure) {
            log.error("outbox_dispatch could_not_mark_failed message_id={} target=KAFKA:{} "
                            + "correlation_id={}",
                    item.id(), item.topic(), correlationId, persistenceFailure);
        }
    }

    private static ThreadFactory s4ThreadFactory() {
        AtomicInteger sequence = new AtomicInteger(1);
        return task -> new Thread(task, "s3-outbox-s4-" + sequence.getAndIncrement());
    }

    @Override
    public void destroy() {
        shutdownS4Workers();
    }

    public void shutdownS4Workers() {
        s4Executor.shutdown();
        try {
            if (!s4Executor.awaitTermination(10, TimeUnit.SECONDS)) {
                int abandoned = s4Executor.shutdownNow().size();
                log.warn("outbox_dispatch target=S4-REST shutdown_timeout abandoned_tasks={}",
                        abandoned);
            }
        } catch (InterruptedException ex) {
            int abandoned = s4Executor.shutdownNow().size();
            Thread.currentThread().interrupt();
            log.warn("outbox_dispatch target=S4-REST shutdown_interrupted abandoned_tasks={}",
                    abandoned);
        }
    }
}
