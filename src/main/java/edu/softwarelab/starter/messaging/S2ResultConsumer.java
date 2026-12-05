package edu.softwarelab.starter.messaging;

import edu.softwarelab.starter.service.S2SettlementResultService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Kafka adapter only. The transactional application service returns after DB
 * commit; the offset is acknowledged afterward, never before commit.
 */
@Component
public class S2ResultConsumer {
    private static final Logger log = LoggerFactory.getLogger(S2ResultConsumer.class);

    public static final String TOPIC = "lab.s2.s3.event.operation-result.v3";
    public static final String GROUP_ID = "s3-payment-service";

    private final S2SettlementResultService resultService;

    public S2ResultConsumer(S2SettlementResultService resultService) {
        this.resultService = resultService;
    }

    @KafkaListener(topics = TOPIC, groupId = GROUP_ID,
            containerFactory = "kafkaListenerContainerFactory")
    public void onResult(MessageEnvelope envelope, Acknowledgment ack) {
        resultService.apply(envelope);
        if (ack != null) {
            ack.acknowledge();
        }
        log.debug("S2 result transaction committed and acknowledged message_id={}",
                envelope == null ? null : envelope.getMessageId());
    }
}
