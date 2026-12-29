package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.integration.s1.S1TransferAccountCheckService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TransferCancellationTest {

    private TransferRepository transfers;
    private TransferService service;

    @BeforeEach
    void setUp() {
        transfers = mock(TransferRepository.class);
        service = new TransferService(
                transfers,
                mock(OutboxRepository.class),
                new ObjectMapper().findAndRegisterModules(),
                mock(S1TransferAccountCheckService.class));
    }

    @Test
    void cancelsPreHoldTransferAndAppendsEvent() {
        UUID id = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        Transfer checking = sample(id, ownerId, TransferStatus.RISK_CHECKING, 1L);
        Transfer cancelled = sample(id, ownerId, TransferStatus.FAILED, 2L);
        when(transfers.findByIdAndOwnerId(id, ownerId))
                .thenReturn(Optional.of(checking))
                .thenReturn(Optional.of(cancelled));
        when(transfers.updateStatus(id, TransferStatus.FAILED, 1L)).thenReturn(true);

        Transfer result = service.cancelTransfer(id, ownerId, "Changed my mind");

        assertEquals(TransferStatus.FAILED, result.status());
        verify(transfers).updateStatus(id, TransferStatus.FAILED, 1L);
        ArgumentCaptor<TransferEvent> captor = ArgumentCaptor.forClass(TransferEvent.class);
        verify(transfers).saveEvent(captor.capture());
        assertEquals(TransferEventType.TRANSFER_FAILED, captor.getValue().eventType());
    }

    @Test
    void rejectsCancellationForInFlightOrTerminalStatuses() {
        UUID id = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        when(transfers.findByIdAndOwnerId(id, ownerId))
                .thenReturn(Optional.of(sample(id, ownerId, TransferStatus.CLEARING, 3L)));

        assertThrows(TransferService.TransferCancellationConflictException.class,
                () -> service.cancelTransfer(id, ownerId, "too late"));

        when(transfers.findByIdAndOwnerId(id, ownerId))
                .thenReturn(Optional.of(sample(id, ownerId, TransferStatus.SETTLED, 4L)));

        assertThrows(TransferService.TransferCancellationConflictException.class,
                () -> service.cancelTransfer(id, ownerId, "already settled"));
    }

    @Test
    void rejectsMissingOrOtherOwnerTransferWithNotFound() {
        UUID id = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        when(transfers.findByIdAndOwnerId(eq(id), eq(ownerId))).thenReturn(Optional.empty());

        assertThrows(NoSuchElementException.class,
                () -> service.cancelTransfer(id, ownerId, "not mine"));
    }

    private static Transfer sample(UUID id, UUID ownerId, TransferStatus status, long version) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(
                id, null, null, null, UUID.randomUUID(), UUID.randomUUID(),
                100_000L, "IRR", status, true, "cancel test", "idem-" + id,
                UUID.randomUUID(), "a".repeat(64), null, null, null,
                now, now, version, ownerId, null, null, null, null,
                "IR120990000000000000000001", "IR330990000000000000000002");
    }
}
