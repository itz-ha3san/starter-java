package edu.softwarelab.starter.messaging;

import java.util.UUID;

import edu.softwarelab.starter.service.S5SettlementResultService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Kafka adapter for S5 settlement results. HTTP Webhook and Kafka deliveries
 * share S5SettlementResultService and its event-id inbox.
 */
@Component
public class S5ResultConsumer {
    private static final Logger log = LoggerFactory.getLogger(S5ResultConsumer.class);

    public static final String TOPIC = "lab.s5.s3.event.operation-result.v3";
    public static final String GROUP_ID = "s3-payment-service";

    private final S5SettlementResultService settlementResults;

    public S5ResultConsumer(S5SettlementResultService settlementResults) {
        this.settlementResults = settlementResults;
    }

    @KafkaListener(topics = TOPIC, groupId = GROUP_ID,
            containerFactory = "kafkaListenerContainerFactory")
    @Transactional
    public void onExternalTransferResult(MessageEnvelope envelope, Acknowledgment ack) {
        UUID eventId = envelope == null ? null : envelope.getMessageId();
        S5SettlementResultService.Outcome outcome = settlementResults.receive(eventId, envelope);
        log.info("S5 settlement event handled event_id={} outcome={} correlation_id={}",
                eventId, outcome, envelope == null ? "-" : envelope.getCorrelationId());
        // MANUAL ack is committed by the listener container after this method
        // returns and the listener's transaction commits.
        if (ack != null) ack.acknowledge();
    }
}
