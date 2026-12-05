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

    public OutboxDispatcher(
            OutboxRepository outboxRepository,
            KafkaTemplate<String, MessageEnvelope> kafkaTemplate,
            ObjectMapper objectMapper,
            S4RiskAssessmentClient s4RiskAssessmentClient,
            S4RiskAssessmentService s4RiskAssessmentService,
            @Value("${s3.outbox.batch-size:25}") int batchSize) {
        this.outboxRepository = outboxRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.s4RiskAssessmentClient = s4RiskAssessmentClient;
        this.s4RiskAssessmentService = s4RiskAssessmentService;
        this.batchSize = Math.max(1, Math.min(batchSize, 200));
    }

    @Scheduled(fixedDelayString = "${s3.outbox.poll-interval-ms:500}")
    public void dispatch() {
        List<OutboxMessage> batch = outboxRepository.claimBatch(batchSize);
        for (OutboxMessage item : batch) {
            try {
                if (S4RiskAssessmentClient.OUTBOX_TOPIC.equals(item.topic())) {
                    S4RiskAssessmentClient.RiskAssessmentRequest request =
                            objectMapper.readValue(item.payload(),
                                    S4RiskAssessmentClient.RiskAssessmentRequest.class);
                    // The outbox row ID is a durable stable UUID used as S4's
                    // Idempotency-Key. message_key carries the originating
                    // correlation ID for HTTP tracing (not the Kafka record key).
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
                    kafkaTemplate.send(item.topic(), item.messageKey(), envelope)
                            .get(15, TimeUnit.SECONDS);
                }
                outboxRepository.markPublished(item.id());
                log.info("Outbox message published messageId={} topic={} attempt={}",
                        item.id(), item.topic(), item.attempts());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                outboxRepository.markFailed(item.id(), ex.toString());
                log.error("Outbox publish interrupted messageId={} topic={} attempt={}",
                        item.id(), item.topic(), item.attempts(), ex);
                return;
            } catch (Exception ex) {
                outboxRepository.markFailed(item.id(), ex.toString());
                log.error("Outbox publish failed messageId={} topic={} attempt={}",
                        item.id(), item.topic(), item.attempts(), ex);
            }
        }
    }
}
