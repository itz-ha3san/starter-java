package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferStatus;
import org.junit.jupiter.api.Test;

class S2CommandPublisherTransportGuardTest {
    @Test
    void refusesToCreateAnS2KafkaOutboxCommandForRestPinnedTransfer() {
        SagaStepRepository steps = mock(SagaStepRepository.class);
        OutboxRepository outbox = mock(OutboxRepository.class);
        S2TransportSelectionRepository selections = mock(S2TransportSelectionRepository.class);
        UUID transferId = UUID.randomUUID();
        when(selections.findOrDefaultKafka(transferId)).thenReturn(S2Transport.REST);
        S2CommandPublisher publisher = new S2CommandPublisher(
                steps, outbox, new ObjectMapper().findAndRegisterModules(), selections);

        assertThrows(IllegalStateException.class, () -> publisher.publishHoldFunds(transfer(transferId)));

        verify(selections).findOrDefaultKafka(transferId);
        verifyNoInteractions(steps, outbox);
    }

    private static Transfer transfer(UUID id) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(
                id, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 2_500_000L, "IRR",
                TransferStatus.RISK_APPROVED, true, "KAN-110 transport guard",
                "kan110-" + id, UUID.randomUUID(), "a".repeat(64),
                "APPROVED", 10, null, now, now, 0L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null);
    }
}
