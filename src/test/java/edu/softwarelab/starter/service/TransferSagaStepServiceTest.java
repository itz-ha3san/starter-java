package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S2Transport;
import edu.softwarelab.starter.domain.S2TransportSelectionRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class TransferSagaStepServiceTest {
    @Test
    void startsApprovedTransferThroughKafkaAndPersistsSagaEvent() {
        TransferRepository transfers = mock(TransferRepository.class);
        S2CommandPublisher kafkaCommands = mock(S2CommandPublisher.class);
        UUID transferId = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        Transfer transfer = approvedTransfer(transferId, correlationId);
        TransferSagaStepService service = new TransferSagaStepService(
                transfers, kafkaCommands, new ObjectMapper());

        when(transfers.findByIdForUpdate(transferId)).thenReturn(Optional.of(transfer));
        when(kafkaCommands.publishHoldFunds(transfer)).thenReturn(commandId);
        when(kafkaCommands.operationId("s2-hold", transferId)).thenReturn(operationId);
        when(transfers.updateStatus(transferId, TransferStatus.HOLDING, transfer.version())).thenReturn(true);

        assertTrue(service.startHold(transferId));

        InOrder order = inOrder(transfers, kafkaCommands);
        order.verify(transfers).findByIdForUpdate(transferId);
        order.verify(kafkaCommands).publishHoldFunds(transfer);
        order.verify(transfers).updateStatus(transferId, TransferStatus.HOLDING, transfer.version());
        order.verify(kafkaCommands).operationId("s2-hold", transferId);
        ArgumentCaptor<TransferEvent> eventCaptor = ArgumentCaptor.forClass(TransferEvent.class);
        order.verify(transfers).saveEvent(eventCaptor.capture());

        TransferEvent event = eventCaptor.getValue();
        assertEquals(transferId, event.transferId());
        assertEquals(TransferEventType.FUNDS_HOLD_REQUESTED, event.eventType());
        assertTrue(event.payload().contains(commandId.toString()));
        assertTrue(event.payload().contains(operationId.toString()));
        assertTrue(event.payload().contains(S2CommandPublisher.HOLD_TOPIC));
        assertTrue(event.payload().contains(correlationId.toString()));
        verify(kafkaCommands).publishHoldFunds(transfer);
    }


    @Test
    void honorsTheImmutableRestPinEvenWhenThisInstanceDefaultsToKafka() {
        TransferRepository transfers = mock(TransferRepository.class);
        S2TransportSelectionRepository selections = mock(S2TransportSelectionRepository.class);
        TransferSagaStepKafkaService kafka = mock(TransferSagaStepKafkaService.class);
        S2RestSagaCoordinator rest = mock(S2RestSagaCoordinator.class);
        UUID transferId = UUID.randomUUID();
        Transfer approved = approvedTransfer(transferId, UUID.randomUUID());
        when(transfers.findById(transferId)).thenReturn(Optional.of(approved));
        // A prior process already pinned this Saga to REST; a new Kafka-default
        // process must resume REST rather than splitting the same transfer.
        when(selections.selectOrGet(transferId, S2Transport.KAFKA)).thenReturn(S2Transport.REST);
        when(rest.startHold(transferId)).thenReturn(true);

        TransferSagaStepService service = new TransferSagaStepService(
                transfers, selections, kafka, rest, "KAFKA");

        assertTrue(service.startHold(transferId));

        verify(selections).selectOrGet(transferId, S2Transport.KAFKA);
        verify(rest).startHold(transferId);
        verifyNoInteractions(kafka);
    }

    @Test
    void refusesTheOldRestHoldOnlyToggleToPreventMixedTransportSaga() {
        assertThrows(IllegalStateException.class, () -> new TransferSagaStepService(
                mock(TransferRepository.class), mock(S2CommandPublisher.class),
                new ObjectMapper(), true));
    }

    @Test
    void doesNotPublishHoldWhenTransferIsNotRiskApproved() {
        TransferRepository transfers = mock(TransferRepository.class);
        S2CommandPublisher kafkaCommands = mock(S2CommandPublisher.class);
        UUID transferId = UUID.randomUUID();
        Transfer transfer = approvedTransfer(transferId, UUID.randomUUID());
        Transfer alreadyHolding = new Transfer(
                transfer.id(), transfer.sourceAccountNumber(), transfer.destAccountNumber(), transfer.destIban(),
                transfer.sourceAccountId(), transfer.destAccountId(), transfer.amount(), transfer.currency(),
                TransferStatus.HOLDING, transfer.isInternal(), transfer.description(), transfer.idempotencyKey(),
                transfer.correlationId(), transfer.requestHash(), transfer.riskDecision(), transfer.riskScore(),
                transfer.externalReference(), transfer.createdAt(), transfer.updatedAt(), transfer.version(),
                transfer.ownerId(), transfer.riskDecisionId(), transfer.reviewReason(),
                transfer.reviewDeadlineAt(), transfer.failureReason());
        when(transfers.findByIdForUpdate(transferId)).thenReturn(Optional.of(alreadyHolding));
        TransferSagaStepService service = new TransferSagaStepService(
                transfers, kafkaCommands, new ObjectMapper());

        assertFalse(service.startHold(transferId));

        verify(kafkaCommands, org.mockito.Mockito.never()).publishHoldFunds(org.mockito.ArgumentMatchers.any());
        verify(transfers, org.mockito.Mockito.never()).updateStatus(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong());
        verify(transfers, org.mockito.Mockito.never()).saveEvent(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void failsWhenTransferIsMissing() {
        TransferRepository transfers = mock(TransferRepository.class);
        UUID transferId = UUID.randomUUID();
        when(transfers.findByIdForUpdate(transferId)).thenReturn(Optional.empty());
        TransferSagaStepService service = new TransferSagaStepService(
                transfers, mock(S2CommandPublisher.class), new ObjectMapper());

        assertThrows(java.util.NoSuchElementException.class, () -> service.startHold(transferId));
        verify(transfers).findByIdForUpdate(transferId);
    }

    private static Transfer approvedTransfer(UUID transferId, UUID correlationId) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(
                transferId, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 250_000L, "IRR",
                TransferStatus.RISK_APPROVED, true, "KAN-109 Kafka default test",
                "kan109-" + transferId, correlationId, "request-hash",
                "APPROVED", 10, null, now, now, 0L,
                UUID.randomUUID(), UUID.randomUUID(), null, null, null);
    }
}
