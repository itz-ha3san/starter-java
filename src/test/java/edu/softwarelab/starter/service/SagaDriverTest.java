package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import edu.softwarelab.starter.domain.SagaDriverRepository;
import edu.softwarelab.starter.domain.SagaStepRepository;
import edu.softwarelab.starter.domain.SagaStepRepository.SagaStep;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class SagaDriverTest {
    private static final UUID TRANSFER_ID = UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b");

    @Mock private SagaDriverRepository candidates;
    @Mock private SagaStepRepository steps;
    @Mock private S2CommandPublisher s2Commands;
    @Mock private SagaCommandService sagaCommands;

    private SagaDriver driver;

    @BeforeEach
    void setUp() {
        driver = new SagaDriver(candidates, steps, s2Commands, sagaCommands);
        when(candidates.claimByStatus(any(TransferStatus.class), anyInt())).thenReturn(List.of());
    }

    @Test
    void repairsMissingHoldCommandForHoldingTransfer() {
        Transfer transfer = transfer(TransferStatus.HOLDING, true);
        when(candidates.claimByStatus(TransferStatus.HOLDING, 50)).thenReturn(List.of(transfer));
        when(steps.find(TRANSFER_ID, "s2-hold")).thenReturn(Optional.empty());

        driver.drive();

        verify(s2Commands).publishHoldFunds(transfer);
        verify(candidates).claimByStatus(TransferStatus.HOLDING, 50);
        verify(candidates).claimByStatus(TransferStatus.EXECUTING, 50);
        verify(candidates).claimByStatus(TransferStatus.COMPENSATING, 50);
    }

    @Test
    void repairsMissingInternalExecuteCommand() {
        Transfer transfer = transfer(TransferStatus.EXECUTING, true);
        when(candidates.claimByStatus(TransferStatus.EXECUTING, 50)).thenReturn(List.of(transfer));
        when(steps.find(TRANSFER_ID, "s2-internal-transfer")).thenReturn(Optional.empty());

        driver.drive();

        verify(s2Commands).publishExecuteInternalTransfer(transfer);
        verify(s2Commands, never()).publishHoldFunds(any());
        verify(s2Commands, never()).publishReleaseFunds(any());
    }

    @Test
    void repairsMissingExternalExecuteUsingStableOutboxMessageIdentity() {
        Transfer transfer = transfer(TransferStatus.EXECUTING, false);
        when(candidates.claimByStatus(TransferStatus.EXECUTING, 50)).thenReturn(List.of(transfer));
        when(sagaCommands.messageId("s5-external-transfer", TRANSFER_ID)).thenReturn(UUID.randomUUID());
        when(candidates.outboxMessageExists(any(UUID.class))).thenReturn(false);

        driver.drive();

        verify(sagaCommands).enqueueExternalTransfer(transfer);
    }

    @Test
    void doesNotEnqueueDuplicateExternalCommandWhenOutboxAlreadyContainsIt() {
        Transfer transfer = transfer(TransferStatus.EXECUTING, false);
        when(candidates.claimByStatus(TransferStatus.EXECUTING, 50)).thenReturn(List.of(transfer));
        when(sagaCommands.messageId("s5-external-transfer", TRANSFER_ID)).thenReturn(UUID.randomUUID());
        when(candidates.outboxMessageExists(any(UUID.class))).thenReturn(true);

        driver.drive();

        verify(sagaCommands, never()).enqueueExternalTransfer(any());
    }

    @Test
    void repairsMissingReleaseCommandButLeavesCompensationNonterminal() {
        Transfer transfer = transfer(TransferStatus.COMPENSATING, false);
        when(candidates.claimByStatus(TransferStatus.COMPENSATING, 50)).thenReturn(List.of(transfer));
        when(steps.find(TRANSFER_ID, "s2-release")).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> driver.drive());

        verify(s2Commands).publishReleaseFunds(transfer);
    }

    @Test
    void doesNotRepublishStepsWithCanonicalPayloadAlreadyPersisted() {
        Transfer transfer = transfer(TransferStatus.HOLDING, true);
        when(candidates.claimByStatus(TransferStatus.HOLDING, 50)).thenReturn(List.of(transfer));
        when(steps.find(TRANSFER_ID, "s2-hold")).thenReturn(Optional.of(
                new SagaStep(UUID.randomUUID(), TRANSFER_ID, "s2-hold", UUID.randomUUID(),
                        "PENDING", 0, "{\"data\":{}}", null, null)));

        driver.drive();

        verifyNoInteractions(s2Commands);
    }

    private static Transfer transfer(TransferStatus status, boolean internal) {
        return new Transfer(
                TRANSFER_ID,
                "012345678901",
                internal ? "109876543210" : null,
                internal ? null : "IR430120000000000000000001",
                UUID.randomUUID(),
                internal ? UUID.randomUUID() : null,
                125000L,
                "IRR",
                status,
                internal,
                "KAN-95 test transfer",
                "kan95-" + status,
                UUID.randomUUID(),
                "request-hash",
                "APPROVED",
                10,
                null,
                OffsetDateTime.now(ZoneOffset.UTC),
                OffsetDateTime.now(ZoneOffset.UTC),
                1L,
                UUID.randomUUID(),
                UUID.randomUUID(),
                null,
                null,
                null);
    }
}
