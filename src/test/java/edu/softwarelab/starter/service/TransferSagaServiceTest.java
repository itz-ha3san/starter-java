package edu.softwarelab.starter.service;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class TransferSagaServiceTest {
    @Mock private TransferRepository transfers;
    @Mock private TransferSagaStepService steps;

    private TransferSagaService service;

    @BeforeEach
    void setUp() {
        service = new TransferSagaService(transfers, steps);
    }

    @Test
    void advancesOnlyRiskApprovedTransfersToHoldStep() {
        Transfer approved = transfer(TransferStatus.RISK_APPROVED);
        when(transfers.findByStatus(TransferStatus.RISK_APPROVED, 50))
                .thenReturn(List.of(approved));

        service.advanceApprovedTransfers();

        verify(steps).startHold(approved.id());
        verify(transfers).findByStatus(TransferStatus.RISK_APPROVED, 50);
    }

    @Test
    void oneFailedTransferDoesNotStopTheRemainingBatch() {
        Transfer first = transfer(TransferStatus.RISK_APPROVED);
        Transfer second = transfer(TransferStatus.RISK_APPROVED);
        when(transfers.findByStatus(TransferStatus.RISK_APPROVED, 50))
                .thenReturn(List.of(first, second));
        doThrow(new IllegalStateException("temporary database failure"))
                .when(steps).startHold(first.id());

        service.advanceApprovedTransfers();

        verify(steps).startHold(first.id());
        verify(steps).startHold(second.id());
    }

    @Test
    void doesNotAttemptSagaProgressionWhenNoTransferIsApproved() {
        when(transfers.findByStatus(TransferStatus.RISK_APPROVED, 50))
                .thenReturn(List.of());

        service.advanceApprovedTransfers();

        verifyNoInteractions(steps);
        verify(transfers).findByStatus(TransferStatus.RISK_APPROVED, 50);
    }

    private static Transfer transfer(TransferStatus status) {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(
                id,
                "001200456789",
                "001200987654",
                null,
                UUID.randomUUID(),
                UUID.randomUUID(),
                250000L,
                "IRR",
                status,
                true,
                "KAN-19 orchestration test",
                "kan19-" + id,
                UUID.randomUUID(),
                "request-hash",
                "APPROVED",
                10,
                null,
                now,
                now,
                0L,
                UUID.randomUUID(),
                UUID.randomUUID(),
                null,
                null,
                null);
    }
}
