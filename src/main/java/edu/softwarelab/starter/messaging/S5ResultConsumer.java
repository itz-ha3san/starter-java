package edu.softwarelab.starter.messaging;

import java.util.UUID;

import edu.softwarelab.starter.service.S5InquiryResultService;
import edu.softwarelab.starter.service.S5SettlementResultService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Component
public class S5ResultConsumer {
    private static final Logger log = LoggerFactory.getLogger(S5ResultConsumer.class);

    public static final String TOPIC = "lab.s5.s3.event.operation-result.v3";
    public static final String GROUP_ID = "s3-payment-service";

    private final S5SettlementResultService settlementResults;
    private final S5InquiryResultService inquiryResults;

    public S5ResultConsumer(S5SettlementResultService settlementResults, S5InquiryResultService inquiryResults) {
        this.settlementResults = settlementResults;
        this.inquiryResults = inquiryResults;
    }

    @KafkaListener(topics = TOPIC, groupId = GROUP_ID, containerFactory = "kafkaListenerContainerFactory")
    public void onExternalTransferResult(MessageEnvelope envelope, Acknowledgment ack) {
        UUID eventId = envelope == null ? null : envelope.getMessageId();

        if (envelope == null || envelope.getMessageType() == null)
            throw new IllegalArgumentException("S5 result envelope and message_type are required");

        switch (envelope.getMessageType()) {
            case "ExecuteExternalTransferResult.v3" -> {
                S5SettlementResultService.Outcome outcome = settlementResults.receive(eventId, envelope);

                log.info("S5 execution result handled event_id={} outcome={} correlation_id={}",
                        eventId, outcome, envelope.getCorrelationId());
            }
            case "InquireExternalTransferResult.v3" -> {
                S5InquiryResultService.Outcome outcome = inquiryResults.receive(envelope);

                log.info("S5 inquiry result handled event_id={} outcome={} correlation_id={}",
                        eventId, outcome, envelope.getCorrelationId());
            }
            default -> throw new IllegalArgumentException("Unsupported S5 result message_type: "
                    + envelope.getMessageType());
        }

        if (ack != null)
            ack.acknowledge();
    }
}
