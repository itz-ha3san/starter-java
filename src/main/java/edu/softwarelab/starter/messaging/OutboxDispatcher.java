package edu.softwarelab.starter.messaging;

import java.util.List;
import java.util.concurrent.TimeUnit;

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
 * Dispatches committed outbox records to Kafka or the S4-RSK REST First-Contract.
 * Delivery is at-least-once: the stable outbox UUID is the S4 Idempotency-Key;
 * a replay after a remote 201 but before local commit therefore returns the
 * same initial S4 decision. S2/S5 continue to use Kafka and their inboxes.
 */
@Component
public class OutboxDispatcher {

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);

    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, MessageEnvelope> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final S4RiskAssessmentClient s4RiskAssessmentClient;
    private final S4RiskAssessmentService s4RiskAssessmentService;
    private final int batchSize;
    private final int kafkaSendTimeoutMs;

    public OutboxDispatcher(
            OutboxRepository outboxRepository,
            KafkaTemplate<String, MessageEnvelope> kafkaTemplate,
            ObjectMapper objectMapper,
            S4RiskAssessmentClient s4RiskAssessmentClient,
            S4RiskAssessmentService s4RiskAssessmentService,
            @Value("${s3.outbox.batch-size:25}") int batchSize,
            @Value("${s3.outbox.kafka-send-timeout-ms:12000}") int kafkaSendTimeoutMs) {
        this.outboxRepository = outboxRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.s4RiskAssessmentClient = s4RiskAssessmentClient;
        this.s4RiskAssessmentService = s4RiskAssessmentService;
        this.batchSize = Math.max(1, Math.min(batchSize, 200));
        if (kafkaSendTimeoutMs < 1) {
            throw new IllegalArgumentException("Kafka outbox send timeout must be positive");
        }
        this.kafkaSendTimeoutMs = kafkaSendTimeoutMs;
    }

    @Scheduled(fixedDelayString = "${s3.outbox.poll-interval-ms:500}")
    public void dispatch() {
        List<OutboxMessage> batch = outboxRepository.claimBatch(batchSize);
        for (OutboxMessage item : batch) {
            String correlationId = "-";
            try {
                if (S4RiskAssessmentClient.OUTBOX_TOPIC.equals(item.topic())) {
                    correlationId = item.messageKey();
                    log.info("outbox_dispatch target=S4-REST attempt={} message_id={} correlation_id={}",
                            item.attempts(), item.id(), correlationId);
                    S4RiskAssessmentClient.RiskAssessmentRequest request =
                            objectMapper.readValue(item.payload(),
                                    S4RiskAssessmentClient.RiskAssessmentRequest.class);
                    // The outbox row ID is a durable stable UUID used as S4's
                    // Idempotency-Key. message_key carries the originating
                    // correlation ID for HTTP tracing (not the Kafka record key).
                    // Start the response-timeout clock immediately before the
                    // outbound S4 call, not when this item was claimed in a batch.
                    if (!outboxRepository.markDispatchStarted(item.id(), item.attempts())) {
                        log.warn("outbox_dispatch skipped_stale_lease message_id={} attempt={}",
                                item.id(), item.attempts());
                        continue;
                    }
                    S4RiskAssessmentClient.RiskAssessment assessment =
                            s4RiskAssessmentClient.assess(
                                    request, item.id(), item.messageKey());
                    if (assessment == null
                            || !request.transaction_id().equals(assessment.transactionId())) {
                        throw new IllegalStateException("S4 response transaction_id does not match request");
                    }
                    s4RiskAssessmentService.applyInitialAssessment(assessment);
                } else {
                    MessageEnvelope envelope =
                            objectMapper.readValue(item.payload(), MessageEnvelope.class);
                    correlationId = envelope.getCorrelationId() == null
                            ? "-" : envelope.getCorrelationId().toString();
                    log.info("outbox_dispatch target=KAFKA:{} attempt={} message_id={} correlation_id={}",
                            item.topic(), item.attempts(), item.id(), correlationId);
                    kafkaTemplate.send(item.topic(), item.messageKey(), envelope)
                            .get(kafkaSendTimeoutMs, TimeUnit.MILLISECONDS);
                }
                outboxRepository.markPublished(item.id());
                log.info("outbox_dispatch result=published message_id={} target={} attempt={}",
                        item.id(), item.topic(), item.attempts());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                outboxRepository.markFailed(item.id(), ex.toString());
                log.error("outbox_dispatch result=interrupted message_id={} target={} attempt={} correlation_id={}",
                        item.id(), item.topic(), item.attempts(), correlationId, ex);
                return;
            } catch (Exception ex) {
                outboxRepository.markFailed(item.id(), ex.toString());
                log.error("outbox_dispatch result=failed message_id={} target={} attempt={} correlation_id={}",
                        item.id(), item.topic(), item.attempts(), item.messageKey(), ex);
            }
        }
    }
}
