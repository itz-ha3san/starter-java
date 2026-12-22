package edu.softwarelab.starter.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.security.ServiceTokenValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class NeighborTransferStatusControllerTest {
    private static final UUID TRANSFER_ID = UUID.randomUUID();
    private static final String S5_SECRET = "test-s5-webhook-service-token-0123456789";
    private static final String NEIGHBOR_SECRET = "test-neighbor-service-token-0123456789";
    private static final String AUTHORIZATION = "Bearer " + NEIGHBOR_SECRET;

    private TransferRepository transfers;
    private NeighborTransferStatusController controller;

    @BeforeEach
    void setUp() {
        transfers = mock(TransferRepository.class);
        controller = new NeighborTransferStatusController(
                transfers, new ServiceTokenValidator(S5_SECRET, NEIGHBOR_SECRET));
    }

    @Test
    void requiresNeighborServiceAuthenticationBeforeReadingTransfer() {
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> controller.getTransferStatus(TRANSFER_ID, null));
        assertThrows(ServiceTokenValidator.UnauthorizedServiceTokenException.class,
                () -> controller.getTransferStatus(TRANSFER_ID, "Bearer wrong-neighbor-token-0123456789"));

        verifyNoInteractions(transfers);
    }

    @Test
    void returnsMinimalSnapshotForAuthenticatedNeighbor() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-22T10:00:00Z");
        Transfer transfer = new Transfer(
                TRANSFER_ID, "001200456789", "001200987654", null,
                UUID.randomUUID(), UUID.randomUUID(), 2_500_000L, "IRR",
                TransferStatus.CLEARING, true, "neighbor status test",
                "neighbor-status-" + TRANSFER_ID, UUID.randomUUID(), "a".repeat(64),
                "APPROVED", 10, null, now, now, 1L);
        when(transfers.findById(TRANSFER_ID)).thenReturn(Optional.of(transfer));

        var response = controller.getTransferStatus(TRANSFER_ID, AUTHORIZATION);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(TRANSFER_ID, response.getBody().id());
        assertEquals("CLEARING", response.getBody().status());
        assertEquals(2_500_000L, response.getBody().amount());
        verify(transfers).findById(TRANSFER_ID);
    }
}