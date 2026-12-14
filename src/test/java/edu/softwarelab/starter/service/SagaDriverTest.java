package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import edu.softwarelab.starter.domain.SagaDriverRepository;
import edu.softwarelab.starter.domain.S2HoldOperationRepository;
import edu.softwarelab.starter.domain.S2TransferTransportRepository;
import edu.softwarelab.starter.domain.S2TransferTransportRepository.Transport;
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
    private static final UUID HOLD_MESSAGE_ID = UUID.nameUUIDFromBytes(
            ("labbank-saga-message:s2-hold:" + TRANSFER_ID).getBytes(java.nio.charset.StandardCharsets.UTF_8));

    @Mock private SagaDriverRepository candidates;
    @Mock private S2HoldOperationRepository restHoldOperations;
    @Mock private S2TransferTransportRepository transports;
    @Mock private SagaStepRepository steps;
    @Mock private S2CommandPublisher s2Commands;
    @Mock private SagaCommandService sagaCommands;

    private SagaDriver driver;

    @BeforeEach
    void setUp() {
        driver = new SagaDriver(candidates, steps, s2Commands, sagaCommands, restHoldOperations, transports);
        when(candidates.claimByStatus(any(TransferStatus.class), anyInt())).thenReturn(List.of());
    }

    @Test
    void repairsMissingHoldCommandForHoldingTransfer() {
    @Test
    void doesNotRepairAnyRestSelectedTransferThroughKafka() {
        Transfer holding = transfer(TransferStatus.HOLDING, true);
        Transfer executing = transfer(TransferStatus.EXECUTING, true);
        Transfer compensating = transfer(TransferStatus.COMPENSATING, true);
        when(candidates.claimByStatus(TransferStatus.HOLDING, 50)).thenReturn(List.of(holding));
        when(candidates.claimByStatus(TransferStatus.EXECUTING, 50)).thenReturn(List.of(executing));
        when(candidates.claimByStatus(TransferStatus.COMPENSATING, 50)).thenReturn(List.of(compensating));
        when(transports.findOrDefaultKafka(any(UUID.class))).thenReturn(Transport.REST);

        driver.drive();

        verify(transports).findOrDefaultKafka(holding.id());
        verify(transports).findOrDefaultKafka(executing.id());
        verify(transports).findOrDefaultKafka(compensating.id());
        verify(s2Commands, never()).publishHoldFunds(any());
        verify(s2Commands, never()).publishExecuteInternalTransfer(any());
        verify(s2Commands, never()).publishReleaseFunds(any());
        verify(sagaCommands, never()).enqueueExternalTransfer(any());
    }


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
    void doesNotPublishKafkaHoldWhenDurableRestHoldOperationExists() {
        Transfer transfer = transfer(TransferStatus.HOLDING, true);
        SagaDriver restAwareDriver = new SagaDriver(
                candidates, steps, s2Commands, sagaCommands, restHoldOperations);
        when(candidates.claimByStatus(TransferStatus.HOLDING, 50)).thenReturn(List.of(transfer));
        when(restHoldOperations.existsByTransferId(TRANSFER_ID)).thenReturn(true);

        restAwareDriver.drive();

        verify(restHoldOperations).existsByTransferId(TRANSFER_ID);
        verify(s2Commands, never()).publishHoldFunds(any());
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

    @Test
    void repairsExistingSagaStepWhenItsCanonicalCommandPayloadIsStillMissing() {
        Transfer transfer = transfer(TransferStatus.HOLDING, true);
        when(candidates.claimByStatus(TransferStatus.HOLDING, 50)).thenReturn(List.of(transfer));
        when(steps.find(TRANSFER_ID, "s2-hold")).thenReturn(Optional.of(
                new SagaStep(UUID.randomUUID(), TRANSFER_ID, "s2-hold", UUID.randomUUID(),
                        "PENDING", 0, null, null, null)));

        driver.drive();

        verify(s2Commands).publishHoldFunds(transfer);
    }

    @Test
    void secondDriverPassAfterPersistedHoldCommandDoesNotPublishDuplicate() {
        Transfer transfer = transfer(TransferStatus.HOLDING, true);
        AtomicReference<SagaStep> persistedStep = new AtomicReference<>();
        when(candidates.claimByStatus(TransferStatus.HOLDING, 50)).thenReturn(List.of(transfer));
        when(steps.find(TRANSFER_ID, "s2-hold"))
                .thenAnswer(invocation -> Optional.ofNullable(persistedStep.get()));
        doAnswer(invocation -> {
            persistedStep.set(new SagaStep(
                    UUID.randomUUID(), TRANSFER_ID, "s2-hold",
                    UUID.nameUUIDFromBytes(("labbank-saga-operation:s2-hold:" + TRANSFER_ID)
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    "PENDING", 0, "{\"message_type\":\"HoldFunds.v3\"}", null, null));
            return HOLD_MESSAGE_ID;
        }).when(s2Commands).publishHoldFunds(transfer);

        driver.drive();
        driver.drive();

        verify(s2Commands).publishHoldFunds(transfer);
    }

    @Test
    void driverDoesNotCreateFinancialCommandsForStatesItDoesNotOwn() {
        when(candidates.claimByStatus(TransferStatus.HOLDING, 50)).thenReturn(List.of());
        when(candidates.claimByStatus(TransferStatus.EXECUTING, 50)).thenReturn(List.of());
        when(candidates.claimByStatus(TransferStatus.COMPENSATING, 50)).thenReturn(List.of());

        driver.drive();

        verifyNoInteractions(s2Commands, sagaCommands);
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
                "KAN-97 test transfer",
                "kan97-" + status,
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
