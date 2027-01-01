package edu.softwarelab.starter.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.fasterxml.jackson.databind.ObjectMapper;

import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.integration.s1.S1AccountClient;
import edu.softwarelab.starter.integration.s1.S1TransferAccountCheckService;
import edu.softwarelab.starter.messaging.S4RiskAssessmentProducer;

class TransferServiceIdempotencyTest {

    private TransferRepository transferRepository;
    private OutboxRepository outboxRepository;
    private TransferService service;
    private S1TransferAccountCheckService s1TransferAccountCheckService;
    private AtomicReference<Transfer> stored;

    @BeforeEach
    void setUp() {
        transferRepository = mock(TransferRepository.class);
        outboxRepository = mock(OutboxRepository.class);
        s1TransferAccountCheckService = mock(S1TransferAccountCheckService.class);
        stored = new AtomicReference<>();

        when(transferRepository.findByIdempotencyKey(anyString()))
                .thenAnswer(invocation -> Optional.ofNullable(stored.get()));
        when(transferRepository.save(any(Transfer.class))).thenAnswer(invocation -> {
            Transfer transfer = invocation.getArgument(0);
            stored.compareAndSet(null, transfer);
            return stored.get();
        });
        when(transferRepository.updateStatus(any(), any(), anyLong())).thenReturn(true);
        when(transferRepository.findById(any())).thenAnswer(invocation ->
                Optional.ofNullable(stored.get()));

        service = new TransferService(
                transferRepository,
                outboxRepository,
                new ObjectMapper().findAndRegisterModules(),
                s1TransferAccountCheckService
        );
    }

    @Test
    void sameIdempotencyKeyAndSameBodyReturnsSameTransferAndDoesNotRepublish() {
        var request = new TransferService.CreateTransferRequest(
                "001200456789",
                "001200987654",
                null,
                2_500_000L,
                "IRR",
                "integration test"
        );

        Transfer first = service.createTransfer(request, "idem-test-001", UUID.randomUUID());
        Transfer replay = service.createTransfer(request, "idem-test-001", UUID.randomUUID());

        assertEquals(first.id(), replay.id());
        assertEquals(first.requestHash(), replay.requestHash());
        verify(outboxRepository, times(1)).enqueue(
                any(UUID.class),
                eq(first.id()),
                eq(S4RiskAssessmentProducer.TOPIC),
                eq(first.id().toString()),
                anyString()
        );
    }

    @Test
    void invalidRequestsAreRejectedBeforeIdempotencyLookupOrFinancialSideEffects() {
        List<TransferService.CreateTransferRequest> invalidRequests = List.of(
                new TransferService.CreateTransferRequest(
                        "123", "0987654321", null, 1L, "IRR", null),
                new TransferService.CreateTransferRequest(
                        "1234567890", "09876A4321", null, 1L, "IRR", null),
                new TransferService.CreateTransferRequest(
                        "1234567890", null, "IR1234", 1L, "IRR", null),
                new TransferService.CreateTransferRequest(
                        "1234567890", null, null, 1L, "IRR", null),
                new TransferService.CreateTransferRequest(
                        "1234567890", "1234567890", null, 1L, "IRR", null),
                new TransferService.CreateTransferRequest(
                        "1234567890", "0987654321", null, 1L, null, null),
                new TransferService.CreateTransferRequest(
                        "1234567890", "0987654321", null, 0L, "IRR", null),
                new TransferService.CreateTransferRequest(
                        "1234567890", "0987654321", null, -1L, "IRR", null),
                new TransferService.CreateTransferRequest(
                        "1234567890", "0987654321", "IR123456789012345678901234",
                        1L, "IRR", null),
                new TransferService.CreateTransferRequest(
                        "1234567890", "", "IR123456789012345678901234",
                        1L, "IRR", null),
                new TransferService.CreateTransferRequest(
                        "1234567890", "0987654321", "",
                        1L, "IRR", null)
        );

        int index = 0;
        for (TransferService.CreateTransferRequest request : invalidRequests) {
            String idempotencyKey = "invalid-service-" + index++;
            assertThrows(
                    IllegalArgumentException.class,
                    () -> service.createTransfer(request, idempotencyKey, UUID.randomUUID()));
        }

        // Validation must run before even reading idempotency state.
        verify(transferRepository, never()).findByIdempotencyKey(anyString());
        // No transfer row/event may be written and no outbox message may be created.
        verifyNoInteractions(transferRepository, outboxRepository);
    }

    @Test
    void s1AccountCheckCompletesBeforeTheWriteTransactionBegins() {
        UUID owner = UUID.randomUUID();
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(s1TransferAccountCheckService.check(
                anyString(), anyString(), anyString(), anyLong(), anyString(), eq(owner)))
                .thenReturn(new S1TransferAccountCheckService.CheckedAccounts(
                        UUID.randomUUID(), UUID.randomUUID(), 5_000_000L, "IRR"));

        TransferService transactionalService = new TransferService(
                transferRepository,
                outboxRepository,
                new ObjectMapper().findAndRegisterModules(),
                s1TransferAccountCheckService,
                transactionManager);
        var request = new TransferService.CreateTransferRequest(
                "001200456789",
                "001200987654",
                null,
                2_500_000L,
                "IRR",
                "transaction boundary test",
                "IR120990000000000000000001",
                "IR330990000000000000000002");

        transactionalService.createTransfer(
                request, "idem-tx-boundary", UUID.randomUUID(), "customer-token", owner);

        InOrder order = org.mockito.Mockito.inOrder(
                s1TransferAccountCheckService, transactionManager, transferRepository);
        order.verify(s1TransferAccountCheckService).check(
                anyString(), anyString(), anyString(), anyLong(), anyString(), eq(owner));
        order.verify(transactionManager).getTransaction(any(TransactionDefinition.class));
        order.verify(transferRepository).save(any(Transfer.class));
    }

    @Test
    void ownerIdentityIsInsertedOnceAndCannotBeChangedByIdempotentReplay() {
        UUID owner = UUID.randomUUID();
        UUID otherOwner = UUID.randomUUID();
        when(s1TransferAccountCheckService.check(
                anyString(), anyString(), anyString(), anyLong(), anyString(), any(UUID.class)))
                .thenReturn(new S1TransferAccountCheckService.CheckedAccounts(
                        UUID.randomUUID(), UUID.randomUUID(), 5_000_000L, "IRR"));

        var request = new TransferService.CreateTransferRequest(
                "001200456789",
                "001200987654",
                null,
                2_500_000L,
                "IRR",
                "owner-scoped transfer",
                "IR120990000000000000000001",
                "IR330990000000000000000002");

        Transfer first = service.createTransfer(
                request, "idem-owner-001", UUID.randomUUID(), "customer-token", owner);
        Transfer replay = service.createTransfer(
                request, "idem-owner-001", UUID.randomUUID(), "customer-token", owner);

        assertEquals(owner, first.ownerId());
        assertEquals(owner, replay.ownerId());
        assertThrows(TransferService.IdempotencyKeyReusedException.class,
                () -> service.createTransfer(
                        request, "idem-owner-001", UUID.randomUUID(), "customer-token", otherOwner));
        assertEquals(owner, stored.get().ownerId(),
                "an idempotent retry must never replace the original owner");
        verify(s1TransferAccountCheckService, times(1)).check(
                anyString(), anyString(), anyString(), anyLong(), anyString(), eq(owner));
        verify(outboxRepository, times(1)).enqueue(
                any(UUID.class), any(UUID.class), anyString(), anyString(), anyString());
        verify(transferRepository, times(1)).lockDailyLimitForSourceAccount(any(UUID.class));
    }


    @Test
    void ownerMismatchFromS1PreventsTransferPersistenceAndRiskDispatch() {
        UUID owner = UUID.randomUUID();
        var request = new TransferService.CreateTransferRequest(
                "001200456789", "001200987654", null, 2_500_000L, "IRR",
                "owner mismatch must not create transfer",
                "IR120990000000000000000001", "IR330990000000000000000002");
        when(s1TransferAccountCheckService.check(
                anyString(), anyString(), anyString(), anyLong(), anyString(), eq(owner)))
                .thenThrow(new S1TransferAccountCheckService.OwnerIdentityMismatchException());

        assertThrows(S1TransferAccountCheckService.OwnerIdentityMismatchException.class,
                () -> service.createTransfer(request, "idem-owner-mismatch", UUID.randomUUID(),
                        "customer-token", owner));

        verify(s1TransferAccountCheckService).check(
                anyString(), anyString(), anyString(), anyLong(), anyString(), eq(owner));
        verify(transferRepository, never()).save(any(Transfer.class));
        verifyNoInteractions(outboxRepository);
    }

    @Test
    void missingOwnerIdentityFromS1PreventsExternalTransferPersistenceAndRiskDispatch() {
        UUID owner = UUID.randomUUID();
        var request = new TransferService.CreateTransferRequest(
                "001200456789", null, "IR430120000000000000000002", 2_500_000L, "IRR",
                "missing owner identity must fail closed",
                "IR120990000000000000000001", null);
        when(s1TransferAccountCheckService.checkExternal(
                anyString(), anyString(), anyString(), anyLong(), anyString(), eq(owner)))
                .thenThrow(new S1AccountClient.S1UnavailableException(
                        "S1 transfer-check response omitted source.owner_id"));

        assertThrows(S1AccountClient.S1UnavailableException.class,
                () -> service.createTransfer(request, "idem-owner-missing-external", UUID.randomUUID(),
                        "customer-token", owner));

        verify(s1TransferAccountCheckService).checkExternal(
                anyString(), anyString(), anyString(), anyLong(), anyString(), eq(owner));
        verify(transferRepository, never()).save(any(Transfer.class));
        verifyNoInteractions(outboxRepository);
    }

    @Test
    void rejectsExternalTransferTargetingInternalLabBankIban() {
        UUID owner = UUID.randomUUID();
        var request = new TransferService.CreateTransferRequest(
                "001200456789", null, "IR330990000000000000000002", 2_500_000L, "IRR",
                "internal bank code on external route",
                "IR120990000000000000000001", null);

        assertThrows(IllegalArgumentException.class,
                () -> service.createTransfer(request, "idem-internal-iban-external", UUID.randomUUID(),
                        "customer-token", owner));

        verify(transferRepository, never()).save(any(Transfer.class));
        verifyNoInteractions(outboxRepository);
    }

    @Test
    void databaseInsertFailureDoesNotQueueRiskAssessment() {
        var request = new TransferService.CreateTransferRequest(
                "001200456789", "001200987654", null, 2_500_000L, "IRR", "db failure");
        when(transferRepository.save(any(Transfer.class)))
                .thenThrow(new IllegalStateException("database unavailable"));

        assertThrows(IllegalStateException.class,
                () -> service.createTransfer(request, "idem-db-failure", UUID.randomUUID()));

        verifyNoInteractions(outboxRepository);
    }

    @Test
    void legacyRowWithoutRequestHashReplaysIdenticalPersistedBusinessFields() {
        OffsetDateTime now = OffsetDateTime.now();
        UUID legacyId = UUID.randomUUID();
        Transfer legacy = new Transfer(
                legacyId, "001200456789", "001200987654", null, null, null,
                2_500_000L, "IRR", edu.softwarelab.starter.domain.TransferStatus.PENDING,
                true, "integration test", "idem-legacy", UUID.randomUUID(),
                null, null, null, null, now, now, 0L);
        stored.set(legacy);

        var replay = new TransferService.CreateTransferRequest(
                "001200456789", "001200987654", null, 2_500_000L, "IRR",
                "integration test", "IR120990000000000000000001", "IR330990000000000000000002");

        assertDoesNotThrow(() -> service.createTransfer(replay, "idem-legacy", UUID.randomUUID()));
        verify(outboxRepository, never()).enqueue(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void legacyRowWithoutRequestHashStillRejectsDifferentPersistedBusinessFields() {
        OffsetDateTime now = OffsetDateTime.now();
        Transfer legacy = new Transfer(
                UUID.randomUUID(), "001200456789", "001200987654", null, null, null,
                2_500_000L, "IRR", edu.softwarelab.starter.domain.TransferStatus.PENDING,
                true, "integration test", "idem-legacy-2", UUID.randomUUID(),
                null, null, null, null, now, now, 0L);
        stored.set(legacy);

        var changed = new TransferService.CreateTransferRequest(
                "001200456789", "001200987654", null, 2_600_000L, "IRR",
                "integration test", "IR120990000000000000000001", "IR330990000000000000000002");

        assertThrows(TransferService.IdempotencyKeyReusedException.class,
                () -> service.createTransfer(changed, "idem-legacy-2", UUID.randomUUID()));
    }

    @Test
    void sameIdempotencyKeyWithDifferentBodyIsRejected() {
        var original = new TransferService.CreateTransferRequest(
                "001200456789",
                "001200987654",
                null,
                2_500_000L,
                "IRR",
                "original"
        );
        var changed = new TransferService.CreateTransferRequest(
                "001200456789",
                "001200987654",
                null,
                2_600_000L,
                "IRR",
                "changed"
        );

        service.createTransfer(original, "idem-test-002", UUID.randomUUID());

        assertThrows(
                TransferService.IdempotencyKeyReusedException.class,
                () -> service.createTransfer(changed, "idem-test-002", UUID.randomUUID())
        );

        verify(outboxRepository, times(1)).enqueue(
                any(UUID.class), any(UUID.class), anyString(), anyString(), anyString());
        verify(transferRepository, never()).lockDailyLimitForSourceAccount(any(UUID.class));
    }

    @Test
    void rejectsTransferExceedingRemainingDailyCumulativeLimit() {
        UUID owner = UUID.randomUUID();
        UUID sourceAccountId = UUID.randomUUID();
        when(s1TransferAccountCheckService.check(
                anyString(), anyString(), anyString(), anyLong(), anyString(), eq(owner)))
                .thenReturn(new S1TransferAccountCheckService.CheckedAccounts(
                        sourceAccountId, UUID.randomUUID(), 50_000_000L, "IRR"));
        when(transferRepository.sumOutgoingAmountSince(eq(sourceAccountId), any(OffsetDateTime.class)))
                .thenReturn(java.math.BigDecimal.valueOf(30_000_000L));

        var request = new TransferService.CreateTransferRequest(
                null, null, null, 25_000_000L, "IRR", "daily cap exceeded",
                "IR120990000000000000000001", "IR330990000000000000000002");

        assertThrows(S1TransferAccountCheckService.TransferNotAllowedException.class,
                () -> service.createTransfer(request, "idem-daily-exceed", UUID.randomUUID(), "customer-token", owner));
        InOrder order = org.mockito.Mockito.inOrder(transferRepository);
        order.verify(transferRepository).lockDailyLimitForSourceAccount(sourceAccountId);
        order.verify(transferRepository).sumOutgoingAmountSince(eq(sourceAccountId), any(OffsetDateTime.class));
        verify(transferRepository, never()).save(any(Transfer.class));
        verify(outboxRepository, never()).enqueue(
                any(UUID.class), any(UUID.class), anyString(), anyString(), anyString());
    }

    @Test
    void allowsTransferMatchingExactRemainingDailyCumulativeLimit() {
        UUID owner = UUID.randomUUID();
        UUID sourceAccountId = UUID.randomUUID();
        when(s1TransferAccountCheckService.check(
                anyString(), anyString(), anyString(), anyLong(), anyString(), eq(owner)))
                .thenReturn(new S1TransferAccountCheckService.CheckedAccounts(
                        sourceAccountId, UUID.randomUUID(), 50_000_000L, "IRR"));
        when(transferRepository.sumOutgoingAmountSince(eq(sourceAccountId), any(OffsetDateTime.class)))
                .thenReturn(java.math.BigDecimal.valueOf(25_000_000L));

        var request = new TransferService.CreateTransferRequest(
                null, null, null, 25_000_000L, "IRR", "daily cap exact",
                "IR120990000000000000000001", "IR330990000000000000000002");

        Transfer saved = service.createTransfer(
                request, "idem-daily-exact", UUID.randomUUID(), "customer-token", owner);

        assertEquals(25_000_000L, saved.amount());
        InOrder order = org.mockito.Mockito.inOrder(transferRepository);
        order.verify(transferRepository).lockDailyLimitForSourceAccount(sourceAccountId);
        order.verify(transferRepository).sumOutgoingAmountSince(eq(sourceAccountId), any(OffsetDateTime.class));
        order.verify(transferRepository).save(any(Transfer.class));
    }
}
