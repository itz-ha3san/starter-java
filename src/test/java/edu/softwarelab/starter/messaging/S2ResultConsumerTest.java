package edu.softwarelab.starter.messaging;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import edu.softwarelab.starter.service.S2SettlementResultService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.Acknowledgment;

class S2ResultConsumerTest {
    private S2SettlementResultService resultService;
    private S2ResultConsumer consumer;
    private Acknowledgment acknowledgment;
    private MessageEnvelope envelope;

    @BeforeEach
    void setUp() {
        resultService = mock(S2SettlementResultService.class);
        acknowledgment = mock(Acknowledgment.class);
        consumer = new S2ResultConsumer(resultService);
        envelope = MessageEnvelope.builder().build();
    }

    @Test
    void acknowledgesOnlyAfterResultServiceReturnsSuccessfully() {
        consumer.onResult(envelope, acknowledgment);

        org.mockito.InOrder order = inOrder(resultService, acknowledgment);
        order.verify(resultService).apply(envelope);
        order.verify(acknowledgment).acknowledge();
    }

    @Test
    void doesNotAcknowledgeWhenResultProcessingFailsSoKafkaCanRedeliver() {
        org.mockito.Mockito.doThrow(new IllegalStateException("simulated persistence failure"))
                .when(resultService).apply(envelope);

        assertThrows(IllegalStateException.class,
                () -> consumer.onResult(envelope, acknowledgment));

        verify(acknowledgment, never()).acknowledge();
    }

    @Test
    void supportsContainerInvocationWithoutManualAcknowledgment() {
        consumer.onResult(envelope, null);
        verify(resultService).apply(envelope);
    }
}
