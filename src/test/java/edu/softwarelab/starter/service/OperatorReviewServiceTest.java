package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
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
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

class OperatorReviewServiceTest {

    private JdbcTemplate jdbc;
    private TransferRepository transfers;
    private OperatorReviewService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        transfers = mock(TransferRepository.class);
        service = new OperatorReviewService(jdbc, transfers, new ObjectMapper());
    }

    @Test
    void retriesEscalatedS5InquiryTransfer() {
        UUID transferId = UUID.randomUUID();
        when(transfers.findById(transferId)).thenReturn(Optional.of(transfer(transferId, TransferStatus.CLEARING)));
        when(jdbc.queryForObject(contains("COUNT(*)"), eq(Integer.class), eq(transferId))).thenReturn(1);
        when(jdbc.update(contains("UPDATE s5_inquiry_tracking"), eq(transferId))).thenReturn(1);
        when(jdbc.update(contains("UPDATE outbox_messages"), eq(transferId), any())).thenReturn(0);
        when(jdbc.update(contains("UPDATE s2_rest_operations"), eq(transferId))).thenReturn(0);

        OperatorReviewService.OperatorActionResult result =
                service.retryEscalatedTransfer(transferId, "S5 restored, re-check status");

        assertEquals("RETRY_QUEUED", result.action());
        assertEquals(TransferStatus.CLEARING, result.status());
        verify(jdbc).update(contains("escalated_at = NULL"), eq(transferId));
    }

    @Test
    void closesClearingTransferViaCompensatingHopAndAppendsEvent() {
        UUID transferId = UUID.randomUUID();
        when(transfers.findById(transferId)).thenReturn(Optional.of(transfer(transferId, TransferStatus.CLEARING)));
        when(jdbc.queryForObject(contains("COUNT(*)"), eq(Integer.class), eq(transferId))).thenReturn(1);
        when(jdbc.update(contains("SET status = 'COMPENSATING'"), eq(transferId), eq("CLEARING"))).thenReturn(1);
        when(jdbc.update(contains("AND status NOT IN ('SETTLED'"), eq("FAILED"), eq(transferId))).thenReturn(1);
        when(jdbc.update(contains("UPDATE s5_inquiry_tracking"), eq(transferId))).thenReturn(1);

        OperatorReviewService.OperatorActionResult result =
                service.closeEscalatedTransfer(transferId, TransferStatus.FAILED, "Hold expired after S5 inquiry");

        assertEquals("CLOSED", result.action());
        assertEquals(TransferStatus.FAILED, result.status());
        verify(jdbc).update(contains("SET status = 'COMPENSATING'"), eq(transferId), eq("CLEARING"));

        ArgumentCaptor<TransferEvent> captor = ArgumentCaptor.forClass(TransferEvent.class);
        verify(transfers).saveEvent(captor.capture());
        assertEquals(TransferEventType.TRANSFER_FAILED, captor.getValue().eventType());
    }

    @Test
    void rejectsMissingTerminalOrUnescalatedTransfers() {
        UUID missingId = UUID.randomUUID();
        when(transfers.findById(missingId)).thenReturn(Optional.empty());
        assertThrows(NoSuchElementException.class,
                () -> service.retryEscalatedTransfer(missingId, "retry"));

        UUID settledId = UUID.randomUUID();
        when(transfers.findById(settledId)).thenReturn(Optional.of(transfer(settledId, TransferStatus.SETTLED)));
        assertThrows(OperatorReviewService.InvalidOperatorActionException.class,
                () -> service.closeEscalatedTransfer(settledId, TransferStatus.FAILED, "close"));

        UUID activeId = UUID.randomUUID();
        when(transfers.findById(activeId)).thenReturn(Optional.of(transfer(activeId, TransferStatus.CLEARING)));
        when(jdbc.queryForObject(contains("COUNT(*)"), eq(Integer.class), eq(activeId))).thenReturn(0);
        assertThrows(OperatorReviewService.InvalidOperatorActionException.class,
                () -> service.retryEscalatedTransfer(activeId, "retry"));
    }

    @Test
    void rejectsInvalidCloseOutcomeAndLimit() {
        UUID id = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class,
                () -> service.closeEscalatedTransfer(id, TransferStatus.SETTLED, "not allowed"));
        assertThrows(IllegalArgumentException.class, () -> service.listEscalations(0));
        assertThrows(IllegalArgumentException.class, () -> service.listEscalations(201));
    }

    private static Transfer transfer(UUID id, TransferStatus status) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(
                id, "123456789012", null, "IR430120000000000000000002",
                UUID.randomUUID(), null, 50_000L, "IRR", status, false,
                "desc", "idem-" + id, UUID.randomUUID(), "a".repeat(64),
                "APPROVED", 10, null, now, now, 1L);
    }
}
