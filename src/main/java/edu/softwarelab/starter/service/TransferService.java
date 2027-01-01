package edu.softwarelab.starter.service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;

import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.OutboxRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.messaging.S4RiskAssessmentProducer;
import edu.softwarelab.starter.messaging.S5ExternalTransferProducer;
import edu.softwarelab.starter.messaging.MessageEnvelope;
import edu.softwarelab.starter.messaging.dto.AssessRiskData;
import edu.softwarelab.starter.messaging.dto.ExecuteExternalTransferData;
import edu.softwarelab.starter.integration.s1.S1TransferAccountCheckService;
import edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient;

/**
 * Orchestrates the payment saga for the S3 service.
 *
 * <p>The production transfer API validates the customer's Sheba ownership and
 * source/destination eligibility through S1 using the customer's Bearer token,
 * persists only the actual S1 account UUIDs, and queues the S4 First-Contract
 * REST assessment through the transactional outbox. S2 hold and downstream
 * Saga progression remain a separate dependency; the assessment adapters do
 * not execute any money movement.
 *
 * <p>Idempotency: the API-level idempotency key and canonical request hash
 * protect the S3 resource. The S4 REST assessment uses a stable outbox UUID as
 * its Idempotency-Key, so a replay after a remote 201/local failure cannot
 * create a second S4 assessment. Kafka operation IDs remain relevant only to
 * the S2/S5 event-driven integrations.
 *
 * <p>Every state transition is recorded with a semantically distinct event
 * type; the outbound command is persisted in the transactional outbox.
 */
@Service
public class TransferService {

    private static final Logger log = LoggerFactory.getLogger(TransferService.class);

    private final TransferRepository transferRepository;
    private final OutboxRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final S1TransferAccountCheckService s1TransferAccountCheckService;
    private final TransactionTemplate writeTransactionTemplate;

    /** Backward-compatible constructor for isolated legacy service tests. */
    public TransferService(TransferRepository transferRepository,
                           OutboxRepository outboxRepository,
                           ObjectMapper objectMapper) {
        this(transferRepository, outboxRepository, objectMapper, null);
    }

    /** Constructor retained for unit tests and non-Spring callers. */
    public TransferService(TransferRepository transferRepository,
                           OutboxRepository outboxRepository,
                           ObjectMapper objectMapper,
                           S1TransferAccountCheckService s1TransferAccountCheckService) {
        this.transferRepository = transferRepository;
        this.outboxRepository = outboxRepository;
        this.objectMapper = objectMapper;
        this.s1TransferAccountCheckService = s1TransferAccountCheckService;
        this.writeTransactionTemplate = null;
    }

    /**
     * Production constructor. The write transaction is opened only after the
     * synchronous S1 ownership/account checks have completed.
     */
    @Autowired
    public TransferService(TransferRepository transferRepository,
                           OutboxRepository outboxRepository,
                           ObjectMapper objectMapper,
                           S1TransferAccountCheckService s1TransferAccountCheckService,
                           PlatformTransactionManager transactionManager) {
        this.transferRepository = transferRepository;
        this.outboxRepository = outboxRepository;
        this.objectMapper = objectMapper;
        this.s1TransferAccountCheckService = s1TransferAccountCheckService;
        this.writeTransactionTemplate = new TransactionTemplate(transactionManager);
    }

    /* -----------------------------------------------------------------
     * Request DTO — exposed as a nested type so the controller can
     * accept it directly as a @RequestBody.
     * ----------------------------------------------------------------- */
    public record CreateTransferRequest(
            String sourceAccountNumber,
            String destAccountNumber,
            String destIban,
            long amount,
            String currency,
            String description,
            String sourceSheba,
            String destinationSheba
    ) {
        public CreateTransferRequest(String sourceAccountNumber, String destAccountNumber,
                                     String destIban, long amount, String currency,
                                     String description) {
            this(sourceAccountNumber, destAccountNumber, destIban, amount, currency,
                    description, null, null);
        }

        public boolean isExternal() {
            return destIban != null && !destIban.isBlank();
        }

        public boolean isInternal() {
            return (destinationSheba != null && !destinationSheba.isBlank())
                    || (destAccountNumber != null && !destAccountNumber.isBlank());
        }
    }

    /** Paginated event-page response returned to the controller. */
    public record EventPage(List<TransferEventDto> data, String nextCursor) {
    }

    /** API-layer view of a {@link TransferEvent}. */
    public record TransferEventDto(
            UUID id,
            UUID transferId,
            String eventType,
            String payload,
            OffsetDateTime occurredAt
    ) {
        public static TransferEventDto from(TransferEvent e) {
            return new TransferEventDto(
                    e.id(),
                    e.transferId(),
                    e.eventType() == null ? null : e.eventType().name(),
                    e.payload(),
                    e.occurredAt()
            );
        }
    }

    /* ----------------------------------------------------------------- */

    /**
     * Create a new transfer, persist it, kick off the risk-assessment saga,
     * and return the persisted Transfer.
     *
     * <p>Idempotent: if the idempotency key already exists, the existing
     * Transfer is returned untouched (no new events are appended and no new
     * S4 REST assessment is queued).
     */
    /**
     * Legacy entry point retained for existing component/unit tests only.
     * The public controller does not use this method: production requests must
     * go through the S1-authorized overload below so S3 never fabricates
     * ledger account identifiers.
     */
    @Deprecated(forRemoval = false)
    @Transactional
    public Transfer createTransfer(CreateTransferRequest req,
                                   String idempotencyKey,
                                   UUID correlationId) {
        return createTransferInternal(req, idempotencyKey, correlationId, null, false, null);
    }

    /**
     * Backward-compatible production entry point. Owner-aware HTTP paths use
     * the overload below; existing callers still provide the S1 customer token.
     */
    public Transfer createTransfer(CreateTransferRequest req,
                                   String idempotencyKey,
                                   UUID correlationId,
                                   String customerBearerToken) {
        return createTransfer(req, idempotencyKey, correlationId, customerBearerToken, null);
    }

    /**
     * Owner-aware production entry point. The authenticated identity is
     * persisted in the transfer INSERT and is never inferred from bank details.
     */
    public Transfer createTransfer(CreateTransferRequest req,
                                   String idempotencyKey,
                                   UUID correlationId,
                                   String customerBearerToken,
                                   UUID ownerId) {
        validate(req);
        validateIdempotencyKey(idempotencyKey);

        // Replay an existing resource before calling S1 again. A retry must
        // remain available even if the account-check provider is temporarily
        // unavailable, and must not repeat a remote validation request.
        Optional<Transfer> existing = transferRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return replayResponse(existing.get(), idempotencyKey, req, fingerprint(req), ownerId);
        }

        if (s1TransferAccountCheckService == null) {
            throw new IllegalStateException("S1 account-check integration is not configured");
        }
        if (req.sourceSheba() == null || !req.sourceSheba().matches("^IR[0-9]{24}$")) {
            throw new IllegalArgumentException("source_sheba must be IR followed by 24 ASCII digits");
        }
        String destinationSheba = req.isExternal() ? req.destIban() : req.destinationSheba();
        if (destinationSheba == null || !destinationSheba.matches("^IR[0-9]{24}$")) {
            throw new IllegalArgumentException("destination_sheba must be IR followed by 24 ASCII digits");
        }
        if (req.sourceSheba().equals(destinationSheba)) {
            throw new IllegalArgumentException("Source and destination Sheba must differ");
        }
        if (req.isExternal() && "099".equals(destinationSheba.substring(4, 7))) {
            throw new IllegalArgumentException(
                    "External transfer cannot target an internal LabBank IBAN (bank code 099); "
                            + "submit an internal transfer instead");
        }
        S1TransferAccountCheckService.CheckedAccounts checked = req.isExternal()
                ? s1TransferAccountCheckService.checkExternal(
                        req.sourceSheba(), destinationSheba, customerBearerToken,
                        req.amount(), correlationId == null ? null : correlationId.toString(), ownerId)
                : s1TransferAccountCheckService.check(
                        req.sourceSheba(), destinationSheba, customerBearerToken,
                        req.amount(), correlationId == null ? null : correlationId.toString(), ownerId);
        if (!"IRR".equals(checked.currency())) {
            throw new IllegalStateException("S1 returned an unsupported account currency");
        }
        // Do not hold a JDBC connection or database transaction while waiting
        // for the S1 HTTP dependency. The second idempotency lookup and every
        // durable write remain atomic inside this short write transaction.
        if (writeTransactionTemplate == null) {
            // Compatibility path for plain unit tests/non-Spring construction.
            return createTransferInternal(req, idempotencyKey, correlationId, checked, true, ownerId);
        }
        return writeTransactionTemplate.execute(status ->
                createTransferInternal(req, idempotencyKey, correlationId, checked, true, ownerId));
    }

    private Transfer createTransferInternal(CreateTransferRequest req,
                                            String idempotencyKey,
                                            UUID correlationId,
                                            S1TransferAccountCheckService.CheckedAccounts checkedAccounts,
                                            boolean useS4RestContract,
                                            UUID ownerId) {

        validate(req);
        validateIdempotencyKey(idempotencyKey);
        UUID correlation = correlationId != null ? correlationId : UUID.randomUUID();

        // GEN-07: same key + same canonical request replays the original resource;
        // same key + different request is a deterministic 409 conflict.
        String requestHash = fingerprint(req);
        Optional<Transfer> existing = transferRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return replayResponse(existing.get(), idempotencyKey, req, requestHash, ownerId);
        }

        if (checkedAccounts != null && checkedAccounts.sourceAccountId() != null) {
            // Serialize concurrent creations for the same source account inside the write
            // transaction so the daily SUM check and transfer INSERT cannot race under READ COMMITTED.
            transferRepository.lockDailyLimitForSourceAccount(checkedAccounts.sourceAccountId());
            OffsetDateTime startOfDayUtc = OffsetDateTime.now(ZoneOffset.UTC)
                    .toLocalDate()
                    .atStartOfDay()
                    .atOffset(ZoneOffset.UTC);
            BigDecimal spentToday = transferRepository.sumOutgoingAmountSince(
                    checkedAccounts.sourceAccountId(), startOfDayUtc);
            BigDecimal totalToday = (spentToday == null ? BigDecimal.ZERO : spentToday)
                    .add(BigDecimal.valueOf(req.amount()));
            if (totalToday.compareTo(BigDecimal.valueOf(checkedAccounts.sourceTransferLimit())) > 0) {
                throw new S1TransferAccountCheckService.TransferNotAllowedException(
                        "Transfer amount exceeds remaining daily limit for source account");
            }
        }

        // 2. Build the new transfer.
        boolean isInternal = req.isInternal();
        if (!isInternal && !req.isExternal()) {
            throw new IllegalArgumentException(
                    "Either dest_account_number (internal) or dest_iban (external) must be provided");
        }
        if (req.sourceSheba() != null && req.destinationSheba() != null
                && req.sourceSheba().equals(req.destinationSheba())) {
            throw new IllegalArgumentException("Source and destination Sheba must differ");
        }
        if (!isInternal && req.destIban() != null) {
            if (req.sourceSheba() != null && req.sourceSheba().equals(req.destIban())) {
                throw new IllegalArgumentException("Source and destination Sheba must differ");
            }
            if (req.destIban().length() == 26 && "099".equals(req.destIban().substring(4, 7))) {
                throw new IllegalArgumentException(
                        "External transfer cannot target an internal LabBank IBAN (bank code 099); "
                                + "submit an internal transfer instead");
            }
            if (checkedAccounts != null && checkedAccounts.destinationAccountId() != null) {
                throw new IllegalArgumentException(
                        "External transfer resolved to an internal LabBank account; "
                                + "submit an internal transfer instead");
            }
        }

        UUID transferId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        Transfer transfer = new Transfer(
                transferId,
                req.sourceAccountNumber(),
                isInternal ? req.destAccountNumber() : null,
                isInternal ? null : req.destIban(),
                checkedAccounts == null ? null : checkedAccounts.sourceAccountId(),
                checkedAccounts == null ? null : checkedAccounts.destinationAccountId(),
                req.amount(),
                req.currency() == null ? "IRR" : req.currency(),
                TransferStatus.PENDING,
                isInternal,
                req.description(),
                idempotencyKey,
                correlation,
                requestHash,
                null,
                null,
                null,
                now,
                now,
                0L,
                ownerId,
                null,
                null,
                null,
                null,
                req.sourceSheba(),
                isInternal ? req.destinationSheba() : null
        );

        Transfer saved = persistCreatedTransfer(transfer, correlation);
        // A concurrent request may have won the unique idempotency-key insert.
        // Repository returns that canonical row; do not append events or dispatch twice.
        if (!saved.id().equals(transfer.id())) {
            return replayResponse(saved, idempotencyKey, req, requestHash, ownerId);
        }

        // 3. Persist the S4 command in the transactional outbox. The transfer,
        // CREATED event, state transition, and outbound command commit atomically.
        UUID riskMessageId;
        String riskChannel;
        if (useS4RestContract) {
            riskMessageId = enqueueS4RiskAssessment(saved);
            riskChannel = S4RiskAssessmentClient.OUTBOX_TOPIC;
        } else {
            MessageEnvelope riskCommand = enqueueAssessRiskCommand(saved);
            riskMessageId = riskCommand.getMessageId();
            riskChannel = S4RiskAssessmentProducer.TOPIC;
        }

        boolean updated = transferRepository.updateStatus(saved.id(), TransferStatus.RISK_CHECKING, saved.version());
        if (!updated) {
            throw new IllegalStateException(
                    "Could not transition newly created transfer to RISK_CHECKING: " + saved.id());
        }
        recordEvent(
                saved.id(),
                TransferEventType.RISK_ASSESSMENT_REQUESTED,
                Map.of(
                        "transition", "PENDING -> RISK_CHECKING",
                        "transfer_id", saved.id().toString(),
                        "correlation_id", correlation.toString(),
                        "message_id", riskMessageId.toString(),
                        "risk_channel", riskChannel,
                        "topic", riskChannel
                )
        );

        Transfer response = transferRepository.findById(saved.id()).orElse(saved);
        try {
            String responseSnapshot = objectMapper.writeValueAsString(response);
            transferRepository.saveResponseSnapshot(idempotencyKey, saved.id(), responseSnapshot);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize idempotency response snapshot", ex);
        }
        return response;
    }

    /**
     * Persist the new transfer and record the initial CREATED event in one
     * transaction.
     */
    protected Transfer persistCreatedTransfer(Transfer transfer, UUID correlationId) {
        Transfer saved = transferRepository.save(transfer);
        // A concurrent request with the same idempotency key may have inserted
        // first. In that case return its canonical aggregate without side effects.
        if (!saved.id().equals(transfer.id())) {
            return saved;
        }
        // LinkedHashMap permits null values. Map.of(...) does not, while one
        // of dest_account_number / dest_iban is intentionally null for each
        // transfer type (internal vs external).
        Map<String, Object> eventPayload = new LinkedHashMap<>();
        eventPayload.put("transfer_id", saved.id().toString());
        eventPayload.put("correlation_id", correlationId.toString());
        eventPayload.put("amount", saved.amount());
        eventPayload.put("currency", saved.currency());
        eventPayload.put("is_internal", saved.isInternal());
        eventPayload.put("source_sheba", saved.sourceSheba());
        eventPayload.put("destination_sheba", saved.destinationSheba());
        eventPayload.put("dest_iban", saved.destIban());
        recordEvent(saved.id(), TransferEventType.CREATED, eventPayload);
        return saved;
    }

    /**
     * Build and send the AssessRisk command to S4. The {@code operation_id}
     * is a fresh UUID — it doubles as S4's idempotency key for this command.
     *
     * <p>This legacy Kafka adapter is retained only for old tests and staged
     * deployments. It uses persisted account IDs as-is and never synthesizes
     * fake UUIDs. The production API uses the S4 REST First-Contract.
     */
    private MessageEnvelope enqueueAssessRiskCommand(Transfer transfer) {
        UUID srcAccountId = transfer.sourceAccountId();
        UUID destAccountId = transfer.destAccountId();

        Map<String, Object> additional = Map.of(
                "transfer_type", transfer.isInternal() ? "INTERNAL" : "EXTERNAL",
                "channel", "API",
                "dest_iban", transfer.destIban() == null ? "" : transfer.destIban()
        );

        AssessRiskData data = new AssessRiskData(
                srcAccountId,
                destAccountId,
                transfer.amount(),
                transfer.currency(),
                additional
        );

        MessageEnvelope envelope = MessageEnvelope.builder()
                .messageId(UUID.randomUUID())
                .schemaVersion(S4RiskAssessmentProducer.SCHEMA_VERSION)
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .occurredAt(OffsetDateTime.now())
                .producer(S4RiskAssessmentProducer.PRODUCER)
                .messageType(S4RiskAssessmentProducer.MESSAGE_TYPE)
                .operationId(UUID.randomUUID())
                .data(data)
                .build();

        enqueue(envelope, S4RiskAssessmentProducer.TOPIC, transfer.id());
        log.info("AssessRisk queued in outbox transfer={} messageId={}",
                transfer.id(), envelope.getMessageId());
        return envelope;
    }

    /**
     * Persist the S4 First-Contract request in the same DB transaction as the
     * transfer. The Outbox dispatcher sends it over HTTP and uses the outbox
     * UUID as S4's stable Idempotency-Key.
     */
    private UUID enqueueS4RiskAssessment(Transfer transfer) {
        UUID idempotencyId = UUID.nameUUIDFromBytes(
                ("s4-risk-assessment:" + transfer.id()).getBytes(StandardCharsets.UTF_8));
        S4RiskAssessmentClient.RiskAssessmentRequest request =
                new S4RiskAssessmentClient.RiskAssessmentRequest(
                        transfer.id(),
                        transfer.isInternal() ? "INTERNAL" : "EXTERNAL",
                        transfer.sourceAccountId(),
                        transfer.isInternal() ? transfer.destAccountId() : null,
                        transfer.isInternal() ? null : transfer.destIban(),
                        transfer.amount(),
                        transfer.currency(),
                        transfer.createdAt());
        try {
            String payload = objectMapper.writeValueAsString(request);
            outboxRepository.enqueue(
                    idempotencyId,
                    transfer.id(),
                    S4RiskAssessmentClient.OUTBOX_TOPIC,
                    transfer.correlationId().toString(),
                    payload);
            log.info("S4 REST risk assessment queued transfer={} requestId={}",
                    transfer.id(), idempotencyId);
            return idempotencyId;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S4 risk assessment for " + transfer.id(), ex);
        }
    }

    private void enqueue(MessageEnvelope envelope, String topic, UUID transferId) {
        try {
            String payload = objectMapper.writeValueAsString(envelope);
            outboxRepository.enqueue(
                    envelope.getMessageId(),
                    transferId,
                    topic,
                    transferId.toString(),
                    payload
            );
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(
                    "Could not serialize outbox message for transfer=" + transferId, ex);
        }
    }

    /**
     * External-transfer execution entry point — currently exercised by tests
     * and by future HOLDING→EXECUTING transitions. For this session we expose
     * it so the S3↔S5 ring is fully wired, but createTransfer does not invoke
     * it (the HOLDING→EXECUTING transition is out of scope).
     */
    @Transactional
    public void sendExecuteExternalTransfer(Transfer transfer) {
        if (transfer.isInternal()) {
            throw new IllegalArgumentException(
                    "External-transfer command only applies to external (IBAN) transfers");
        }
        if (transfer.destIban() == null) {
            throw new IllegalArgumentException("dest_iban is required for external transfer");
        }
        ExecuteExternalTransferData data = new ExecuteExternalTransferData(
                transfer.destIban(),
                transfer.amount(),
                transfer.currency()
        );
        MessageEnvelope envelope = MessageEnvelope.builder()
                .messageId(UUID.randomUUID())
                .schemaVersion(S5ExternalTransferProducer.SCHEMA_VERSION)
                .transactionId(transfer.id())
                .correlationId(transfer.correlationId())
                .occurredAt(OffsetDateTime.now())
                .producer(S5ExternalTransferProducer.PRODUCER)
                .messageType(S5ExternalTransferProducer.MESSAGE_TYPE)
                .operationId(UUID.randomUUID())
                .data(data)
                .build();
        enqueue(envelope, S5ExternalTransferProducer.TOPIC, transfer.id());
    }

    /* ----------------------------------------------------------------- */

    public Transfer getTransfer(UUID id) {
        return transferRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + id));
    }

    /** Returns a transfer only within the authenticated owner's data scope. */
    public Transfer getTransfer(UUID id, UUID ownerId) {
        if (ownerId == null) {
            throw new IllegalArgumentException("Authenticated owner id is required");
        }
        return transferRepository.findByIdAndOwnerId(id, ownerId)
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + id));
    }

    /**
     * Cancels an owner's transfer before funds reservation or external clearing
     * begins. Transfers already in {@code HOLDING}, {@code FUNDS_RESERVED},
     * {@code CLEARING}, {@code EXECUTING}, {@code COMPENSATING}, or terminal
     * states return {@code 409 CONFLICT} so in-flight money is never orphaned.
     */
    @Transactional
    public Transfer cancelTransfer(UUID id, UUID ownerId, String reason) {
        if (ownerId == null) {
            throw new IllegalArgumentException("Authenticated owner id is required");
        }
        Transfer transfer = transferRepository.findByIdAndOwnerId(id, ownerId)
                .orElseThrow(() -> new NoSuchElementException("Transfer not found: " + id));
        boolean cancellable = switch (transfer.status()) {
            case PENDING, RISK_CHECKING, RISK_MANUAL_REVIEW, RISK_APPROVED, HOLD_FAILED -> true;
            default -> false;
        };
        if (!cancellable) {
            throw new TransferCancellationConflictException(
                    "Transfer in status " + transfer.status() + " cannot be cancelled");
        }
        if (!transferRepository.updateStatus(id, TransferStatus.FAILED, transfer.version())) {
            throw new TransferCancellationConflictException(
                    "Transfer status changed concurrently and could not be cancelled");
        }
        String safeReason = (reason == null || reason.isBlank()) ? "Cancelled by customer" : reason.trim();
        if (safeReason.length() > 500) {
            safeReason = safeReason.substring(0, 500);
        }
        recordEvent(id, TransferEventType.TRANSFER_FAILED, Map.of(
                "source", "CUSTOMER_CANCEL",
                "previous_status", transfer.status().name(),
                "reason", safeReason));
        return transferRepository.findByIdAndOwnerId(id, ownerId)
                .orElseThrow(() -> new IllegalStateException("Cancelled transfer could not be reloaded: " + id));
    }

    /**
     * Retrieves owner-scoped transfer history. The authenticated owner and all
     * filters are applied by the repository before ordering and pagination.
     */
    public TransferHistoryPage<Transfer> getTransferHistory(
            UUID ownerId,
            TransferHistoryFilter filter,
            String encodedCursor,
            Integer requestedLimit) {
        if (ownerId == null) {
            throw new IllegalArgumentException("Authenticated owner id is required for transfer history");
        }
        if (filter == null) {
            throw new IllegalArgumentException("Transfer history filter is required");
        }
        int pageSize = TransferHistoryPagination.resolveLimit(requestedLimit);
        String fingerprint = TransferHistoryCursor.fingerprint(ownerId.toString(), filter);
        TransferHistoryCursor cursor = encodedCursor == null
                ? null : TransferHistoryCursor.decode(encodedCursor, fingerprint);
        List<Transfer> rows = transferRepository.findHistory(ownerId, filter, cursor, pageSize + 1);
        return TransferHistoryPagination.fromFetchedRows(
                rows, pageSize,
                transfer -> new TransferHistoryCursor(
                        transfer.createdAt(), transfer.id(), fingerprint).encode());
    }

    /**
     * Read-only transfer history for authenticated S6 reconciliation reads.
     * Callers must verify S6_TO_S3_SERVICE_TOKEN before invoking this method.
     */
    public TransferHistoryPage<Transfer> getTransferHistoryForService(
            TransferHistoryFilter filter,
            String encodedCursor,
            Integer requestedLimit) {
        if (filter == null) {
            throw new IllegalArgumentException("Transfer history filter is required");
        }
        int pageSize = TransferHistoryPagination.resolveLimit(requestedLimit);
        String fingerprint = TransferHistoryCursor.fingerprint("service:s6", filter);
        TransferHistoryCursor cursor = encodedCursor == null
                ? null : TransferHistoryCursor.decode(encodedCursor, fingerprint);
        List<Transfer> rows = transferRepository.findHistoryForService(filter, cursor, pageSize + 1);
        return TransferHistoryPagination.fromFetchedRows(
                rows, pageSize,
                transfer -> new TransferHistoryCursor(
                        transfer.createdAt(), transfer.id(), fingerprint).encode());
    }

    /**
     * Returns a page of events for the given transfer, ordered by
     * {@code occurred_at} descending.
     *
     * @param transferId transfer id
     * @param cursor     ISO-8601 offset-date-time string of the oldest event in
     *                   the previous page; {@code null} for the first page
     * @param limit      page size (1..200; values outside this range are rejected with 400)
     */
    public EventPage getTransferEvents(UUID transferId, String cursor, Integer limit) {
        return getTransferEventsInternal(transferId, cursor, limit);
    }

    /** Returns events only after verifying that the transfer belongs to the owner. */
    public EventPage getTransferEvents(UUID transferId, String cursor, Integer limit, UUID ownerId) {
        if (ownerId == null) {
            throw new IllegalArgumentException("Authenticated owner id is required");
        }
        if (transferRepository.findByIdAndOwnerId(transferId, ownerId).isEmpty()) {
            throw new NoSuchElementException("Transfer not found: " + transferId);
        }
        return getTransferEventsInternal(transferId, cursor, limit);
    }

    private EventPage getTransferEventsInternal(UUID transferId, String cursor, Integer limit) {
        int pageSize = TransferHistoryPagination.resolveLimit(limit);

        if (transferRepository.findById(transferId).isEmpty()) {
            throw new NoSuchElementException("Transfer not found: " + transferId);
        }

        if (cursor != null) {
            validateEventCursor(cursor);
        }
        List<TransferEvent> events = transferRepository.findEvents(transferId, cursor, pageSize + 1);

        String nextCursor = null;
        List<TransferEvent> page;
        if (events.size() > pageSize) {
            page = events.subList(0, pageSize);
            TransferEvent oldestInPage = page.get(pageSize - 1);
            nextCursor = oldestInPage.occurredAt().toString() + "|" + oldestInPage.id();
        } else {
            page = events;
        }

        List<TransferEventDto> dtos = page.stream().map(TransferEventDto::from).toList();
        return new EventPage(dtos, nextCursor);
    }

    /* ----------------------------------------------------------------- */

    private static void validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        if (idempotencyKey.length() > 255) {
            throw new IllegalArgumentException("Idempotency-Key must be at most 255 characters");
        }
    }

    private void validate(CreateTransferRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("Request body is required");
        }
        if (req.amount() <= 0) {
            throw new IllegalArgumentException("amount must be a positive signed 64-bit integer");
        }
        if (!"IRR".equals(req.currency())) {
            throw new IllegalArgumentException("currency is required and must be IRR");
        }
        if (req.destIban() != null && req.destIban().isBlank()) {
            throw new IllegalArgumentException("dest_iban must not be blank");
        }

        // Canonical Sheba-only validation (HTTP API path).
        if (req.sourceSheba() != null || req.destinationSheba() != null) {
            if (req.sourceSheba() == null || !req.sourceSheba().matches("^IR[0-9]{24}$")) {
                throw new IllegalArgumentException("source_sheba must be IR followed by 24 ASCII digits");
            }
            if (req.destinationSheba() != null && req.destinationSheba().isBlank()) {
                throw new IllegalArgumentException("destination_sheba must not be blank");
            }
            boolean hasInternalSheba = req.destinationSheba() != null;
            boolean hasExternalIban = req.destIban() != null;
            if (hasInternalSheba == hasExternalIban) {
                throw new IllegalArgumentException(
                        "exactly one of destination_sheba or dest_iban must be provided");
            }
            if (hasInternalSheba && !req.destinationSheba().matches("^IR[0-9]{24}$")) {
                throw new IllegalArgumentException(
                        "destination_sheba must be IR followed by 24 ASCII digits");
            }
            if (hasExternalIban && !req.destIban().matches("^IR[0-9]{24}$")) {
                throw new IllegalArgumentException("dest_iban must be IR followed by 24 ASCII digits");
            }
            return;
        }

        // Legacy internal callers (account-number-only unit tests).
        if (req.sourceAccountNumber() == null
                || !req.sourceAccountNumber().matches("^[0-9]{10,12}$")) {
            throw new IllegalArgumentException(
                    "source_account_number must contain 10-12 ASCII digits");
        }
        if (req.destAccountNumber() != null && req.destAccountNumber().isBlank()) {
            throw new IllegalArgumentException("dest_account_number must not be blank");
        }
        boolean hasInternalDestination = req.destAccountNumber() != null;
        boolean hasExternalDestination = req.destIban() != null;
        if (hasInternalDestination == hasExternalDestination) {
            throw new IllegalArgumentException(
                    "exactly one of dest_account_number or dest_iban must be provided");
        }
        if (hasInternalDestination) {
            if (!req.destAccountNumber().matches("^[0-9]{10,12}$")) {
                throw new IllegalArgumentException(
                        "dest_account_number must contain 10-12 ASCII digits");
            }
            if (req.sourceAccountNumber().equals(req.destAccountNumber())) {
                throw new IllegalArgumentException(
                        "source_account_number and dest_account_number must be different");
            }
        }
        if (hasExternalDestination && !req.destIban().matches("^IR[0-9]{24}$")) {
            throw new IllegalArgumentException("dest_iban must be IR followed by 24 ASCII digits");
        }
    }

    private void recordEvent(UUID transferId, TransferEventType type, Object payload) {
        try {
            // transfer_events.payload is PostgreSQL JSONB. Map.toString() is
            // not JSON (it uses '=' between keys and values), so serialize
            // every event payload through Jackson before persisting it.
            String payloadJson = payload == null ? null : objectMapper.writeValueAsString(payload);
            transferRepository.saveEvent(new TransferEvent(
                    UUID.randomUUID(),
                    transferId,
                    type,
                    payloadJson,
                    OffsetDateTime.now()
            ));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                    "Could not serialize " + type + " event payload for transfer=" + transferId, e);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to persist " + type + " event for transfer=" + transferId, e);
        }
    }

    private static void validateEventCursor(String cursor) {
        int separator = cursor.lastIndexOf('|');
        if (separator <= 0 || separator == cursor.length() - 1) {
            throw new IllegalArgumentException("Invalid event cursor");
        }
        try {
            OffsetDateTime.parse(cursor.substring(0, separator));
            UUID.fromString(cursor.substring(separator + 1));
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid event cursor", ex);
        }
    }

    private Transfer replayResponse(Transfer existing, String idempotencyKey,
                                    CreateTransferRequest req, String incomingHash,
                                    UUID requestedOwnerId) {
        assertSameRequest(existing, req, incomingHash);
        if (requestedOwnerId != null && !requestedOwnerId.equals(existing.ownerId())) {
            throw new IdempotencyKeyReusedException(
                    "Idempotency-Key is already associated with a different authenticated owner");
        }
        log.info("Idempotency replay transfer={} status={}", existing.id(), existing.status());
        Optional<String> snapshot = transferRepository.findResponseSnapshotByIdempotencyKey(idempotencyKey);
        if (snapshot.isPresent()) {
            try {
                return objectMapper.readValue(snapshot.get(), Transfer.class);
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("Stored idempotency response snapshot is invalid", ex);
            }
        }
        // Compatibility for transfers created before response snapshots were introduced.
        return existing;
    }

    private void assertSameRequest(Transfer existing, CreateTransferRequest req, String incomingHash) {
        String storedHash = existing.requestHash();
        if (storedHash == null) {
            // Legacy rows predate request_hash and do not persist the S1 validation
            // shebas. Compare the canonical business fields actually stored on the
            // row instead of hashing an incomplete reconstructed request (which
            // would never match the 8-field fingerprint of a legitimate replay).
            boolean samePersistedFields =
                    java.util.Objects.equals(existing.sourceAccountNumber(), req.sourceAccountNumber())
                    && java.util.Objects.equals(existing.destAccountNumber(), req.destAccountNumber())
                    && java.util.Objects.equals(existing.destIban(), req.destIban())
                    && existing.amount() == req.amount()
                    && java.util.Objects.equals(
                            existing.currency() == null ? "IRR" : existing.currency(),
                            req.currency() == null ? "IRR" : req.currency())
                    && java.util.Objects.equals(existing.description(), req.description());
            if (!samePersistedFields) {
                throw new IdempotencyKeyReusedException(
                        "Idempotency-Key was already used with a different request body");
            }
            return;
        }
        if (!storedHash.equals(incomingHash)) {
            throw new IdempotencyKeyReusedException(
                    "Idempotency-Key was already used with a different request body");
        }
    }

    private String fingerprint(CreateTransferRequest req) {
        // Length-prefix each field: null (-1:) and empty (0:) are distinct,
        // and delimiters/newlines inside descriptions cannot cause collisions.
        StringBuilder canonical = new StringBuilder();
        appendCanonicalField(canonical, req.sourceAccountNumber());
        appendCanonicalField(canonical, req.destAccountNumber());
        appendCanonicalField(canonical, req.destIban());
        appendCanonicalField(canonical, Long.toString(req.amount()));
        appendCanonicalField(canonical, req.currency() == null ? "IRR" : req.currency());
        appendCanonicalField(canonical, req.description());
        appendCanonicalField(canonical, req.sourceSheba());
        appendCanonicalField(canonical, req.destinationSheba());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is not available", impossible);
        }
    }

    private static void appendCanonicalField(StringBuilder target, String value) {
        if (value == null) {
            target.append("-1:");
        } else {
            target.append(value.length()).append(':').append(value);
        }
    }

    public static final class IdempotencyKeyReusedException extends RuntimeException {
        public IdempotencyKeyReusedException(String message) {
            super(message);
        }
    }

    public static final class TransferCancellationConflictException extends RuntimeException {
        public TransferCancellationConflictException(String message) {
            super(message);
        }
    }

}
