package edu.softwarelab.starter.integration.s1;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S1TransferRecheckServiceTest {
    private static final UUID TRANSFER_ID = UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b");
    private static final UUID OWNER_ID = UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ab");
    private static final UUID SOURCE_ID = UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ac");
    private static final UUID DESTINATION_ID = UUID.fromString("0192f5a0-6666-7ccc-8ddd-0123456789ab");

    private S1TransferRecheckClient client;
    private S1TransferRecheckService service;

    @BeforeEach
    void setUp() {
        client = mock(S1TransferRecheckClient.class);
        service = new S1TransferRecheckService(client, true, true);
    }

    @Test
    void acceptsFreshEligibleRecheckOnlyWhenAllPersistedIdentityAndStatusFactsMatch() {
        Transfer transfer = internalTransfer();
        when(client.recheck(transfer, "correlation"))
                .thenReturn(response(true, "OK", OWNER_ID, true, true, 50000000));

        var result = service.revalidate(transfer, "correlation");

        assertTrue(result.performed());
        assertTrue(result.eligible());
        assertEquals("OK", result.reasonCode());
    }

    @Test
    void deniesTransferWhenS1ReportsCurrentLimitBelowTransferAmount() {
        Transfer transfer = internalTransfer();
        when(client.recheck(transfer, "correlation"))
                .thenReturn(response(false, "TRANSFER_LIMIT_EXCEEDED",
                        OWNER_ID, true, true, 200000));

        var result = service.revalidate(transfer, "correlation");

        assertTrue(result.performed());
        assertFalse(result.eligible());
        assertEquals("TRANSFER_LIMIT_EXCEEDED", result.reasonCode());
    }

    @Test
    void deniesTransferWhenS1ReportsTheSourceOwnerChanged() {
        Transfer transfer = internalTransfer();
        UUID anotherOwner = UUID.fromString("0192f5a0-9999-7aaa-8bbb-0123456789ab");
        when(client.recheck(transfer, "correlation"))
                .thenReturn(response(true, "OK", anotherOwner, true, true, 50000000));

        var result = service.revalidate(transfer, "correlation");

        assertFalse(result.eligible());
        assertEquals("OWNER_MISMATCH", result.reasonCode());
    }

    @Test
    void rejectsStaleRecheckResponseAsUnavailableInsteadOfAcceptingIt() {
        Transfer transfer = internalTransfer();
        when(client.recheck(transfer, "correlation"))
                .thenReturn(response(true, "OK", OWNER_ID, true, true, 50000000,
                        OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(2)));

        assertThrows(S1TransferRecheckClient.ServiceUnavailableException.class,
                () -> service.revalidate(transfer, "correlation"));
    }

    @Test
    void rejectsContradictoryEligibleResponseForInactiveSource() {
        Transfer transfer = internalTransfer();
        when(client.recheck(transfer, "correlation"))
                .thenReturn(response(true, "OK", OWNER_ID, false, true, 50000000));

        assertThrows(S1TransferRecheckClient.ServiceUnavailableException.class,
                () -> service.revalidate(transfer, "correlation"));
    }

    @Test
    void rejectsIncompleteOrMismatchedSourceAccountResponse() {
        Transfer transfer = internalTransfer();
        var response = response(true, "OK", OWNER_ID, true, true, 50000000);
        var wrongSource = new S1TransferRecheckClient.SourceAccount(
                UUID.randomUUID(), OWNER_ID, true, true,
                new S1TransferRecheckClient.Money(50000000, "IRR"));
        var bad = new S1TransferRecheckClient.TransferRecheckResponse(
                TRANSFER_ID, true, "OK", OffsetDateTime.now(ZoneOffset.UTC),
                wrongSource, response.destination());

        when(client.recheck(transfer, "correlation")).thenReturn(bad);

        assertThrows(S1TransferRecheckClient.ServiceUnavailableException.class,
                () -> service.revalidate(transfer, "correlation"));
    }

    @Test
    void doesNotAllowDisabledRevalidationWhenOwnerAuthenticationIsEnabled() {
        S1TransferRecheckService disabled = new S1TransferRecheckService(client, false, true);

        assertThrows(S1TransferRecheckService.ConfigurationException.class,
                () -> disabled.revalidate(internalTransfer(), "correlation"));
        verifyNoInteractions(client);
    }

    @Test
    void preservesLocalDevelopmentWhenBothOwnerAuthAndRevalidationAreDisabled() {
        S1TransferRecheckService local = new S1TransferRecheckService(client, false, false);

        var result = local.revalidate(internalTransfer(), "correlation");

        assertFalse(result.performed());
        assertTrue(result.eligible());
        verifyNoInteractions(client);
    }

    private static Transfer internalTransfer() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return new Transfer(
                TRANSFER_ID, "001200456789", "001200987654", null,
                SOURCE_ID, DESTINATION_ID, 250000L, "IRR", TransferStatus.RISK_MANUAL_REVIEW,
                true, "reviewed transfer", "idem-test", UUID.randomUUID(),
                "a".repeat(64), "REVIEW", null, null, now.minusMinutes(1),
                now, 4L, OWNER_ID, UUID.randomUUID(),
                "MANUAL_REVIEW", now.plusHours(1), null);
    }

    private static S1TransferRecheckClient.TransferRecheckResponse response(
            boolean eligible, String reason, UUID owner,
            boolean sourceActive, boolean ownerActive, long limit) {
        return response(eligible, reason, owner, sourceActive, ownerActive, limit,
                OffsetDateTime.now(ZoneOffset.UTC));
    }

    private static S1TransferRecheckClient.TransferRecheckResponse response(
            boolean eligible, String reason, UUID owner,
            boolean sourceActive, boolean ownerActive, long limit,
            OffsetDateTime checkedAt) {
        return new S1TransferRecheckClient.TransferRecheckResponse(
                TRANSFER_ID, eligible, reason, checkedAt,
                new S1TransferRecheckClient.SourceAccount(
                        SOURCE_ID, owner, sourceActive, ownerActive,
                        new S1TransferRecheckClient.Money(limit, "IRR")),
                new S1TransferRecheckClient.DestinationAccount(
                        true, DESTINATION_ID, true, true));
    }
}
