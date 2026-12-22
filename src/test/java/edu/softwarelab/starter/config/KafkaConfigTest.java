package edu.softwarelab.starter.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.softwarelab.starter.messaging.MessageEnvelope;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.backoff.FixedBackOff;

class KafkaConfigTest {

    @Test
    void listenerContainerUsesManualAckAndBoundedRetryErrorHandler() {
        KafkaConfig config = new KafkaConfig();
        ReflectionTestUtils.setField(config, "bootstrapServers", "localhost:9092");
        ReflectionTestUtils.setField(config, "requestTimeoutMs", 5000);
        ReflectionTestUtils.setField(config, "deliveryTimeoutMs", 10000);

        ConsumerFactory<String, MessageEnvelope> consumerFactory = config.consumerFactory();
        ConcurrentKafkaListenerContainerFactory<String, MessageEnvelope> factory =
                config.kafkaListenerContainerFactory(consumerFactory);

        assertEquals(ContainerProperties.AckMode.MANUAL,
                factory.getContainerProperties().getAckMode());
        Object commonHandler = ReflectionTestUtils.getField(factory, "commonErrorHandler");
        DefaultErrorHandler handler = assertInstanceOf(DefaultErrorHandler.class, commonHandler);
        Object tracker = ReflectionTestUtils.getField(handler, "failureTracker");
        assertNotNull(tracker);
        FixedBackOff backOff = assertInstanceOf(FixedBackOff.class,
                ReflectionTestUtils.getField(tracker, "backOff"));
        assertEquals(1000L, backOff.getInterval());
        assertEquals(5L, backOff.getMaxAttempts());
        assertTrue(handler.isSeekAfterError());
    }
}
