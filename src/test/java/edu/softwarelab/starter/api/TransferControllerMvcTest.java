package edu.softwarelab.starter.api;

import static org.hamcrest.Matchers.containsString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.security.S1CustomerIdentityResolver;
import edu.softwarelab.starter.security.ServiceTokenValidator;
import edu.softwarelab.starter.service.TransferHistoryFilter;
import edu.softwarelab.starter.service.TransferHistoryPage;
import edu.softwarelab.starter.service.TransferService;
import edu.softwarelab.starter.integration.s4.S4CallbackJwtVerifier;

@WebMvcTest(controllers = TransferController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class TransferControllerMvcTest {
    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TransferService transferService;

    @MockitoBean
    private S1CustomerIdentityResolver identityResolver;

    @MockitoBean
    private ServiceTokenValidator serviceTokenValidator;

    @MockitoBean
    private S4CallbackJwtVerifier callbackJwtVerifier;

    private static final UUID TRANSFER_ID = UUID.fromString("0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11");
    private static final UUID CORRELATION_ID = UUID.fromString("0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c21");
    private static final UUID OWNER_ID = UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ab");

    @BeforeEach
    void configureS1CustomerIdentity() {
        lenient().when(identityResolver.authenticate(isNull(), any()))
                .thenThrow(new S1CustomerIdentityResolver.AuthenticationException());
        lenient().when(identityResolver.authenticate(org.mockito.ArgumentMatchers.anyString(), any()))
                .thenAnswer(invocation -> {
                    String authorization = invocation.getArgument(0);
                    if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
                        throw new S1CustomerIdentityResolver.AuthenticationException();
                    }
                    String token = authorization.substring(7);
                    if (token.isBlank()) throw new S1CustomerIdentityResolver.AuthenticationException();
                    return new S1CustomerIdentityResolver.AuthenticatedCustomer(OWNER_ID, token);
                });
    }


    @Test
    void createTransferLogDoesNotContainTokenIdempotencyKeyOrTransactionDetails() throws Exception {
        Transfer transfer = sampleTransfer();
        when(transferService.createTransfer(
                any(), anyString(), eq(CORRELATION_ID), eq("sensitive-customer-token"), eq(OWNER_ID)))
                .thenReturn(transfer);

        Logger logger = (Logger) LoggerFactory.getLogger(TransferController.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            mockMvc.perform(post("/api/v1/transfers")
                            .header("Idempotency-Key", "sensitive-idempotency-marker")
                            .header("X-Correlation-ID", CORRELATION_ID.toString())
                            .header("Authorization", "Bearer sensitive-customer-token")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "source_sheba": "IR120990000000000000000001",
                                      "destination_sheba": "IR330990000000000000000002",
                                      "amount": 250000,
                                      "currency": "IRR",
                                      "description": "sensitive-transfer-description"
                                    }
                                    """))
                    .andExpect(status().isCreated());

            String logs = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .collect(Collectors.joining("\\n"));
            assertThat(logs).contains(CORRELATION_ID.toString());
            assertThat(logs).doesNotContain(
                    "sensitive-customer-token",
                    "sensitive-idempotency-marker",
                    "1234567890",
                    "0987654321",
                    "IR120990000000000000000001",
                    "IR330990000000000000000002",
                    "250000",
                    "sensitive-transfer-description");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void createTransferReturns201LocationAndSnakeCaseBody() throws Exception {
        Transfer transfer = sampleTransfer();

        when(transferService.createTransfer(
                any(), eq("idem-001"), eq(CORRELATION_ID), eq("customer-token"), eq(OWNER_ID)))
                .thenReturn(transfer);

        mockMvc.perform(post("/api/v1/transfers")
                        .header("Idempotency-Key", "idem-001")
                        .header("X-Correlation-ID", CORRELATION_ID.toString())
                        .header("Authorization", "Bearer customer-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "source_account_number": "999999999999",
                                  "dest_account_number": "888888888888",
                                  "source_sheba": "IR120990000000000000000001",
                                  "destination_sheba": "IR330990000000000000000002",
                                  "amount": 250000,
                                  "currency": "IRR",
                                  "description": "test transfer"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", containsString("/api/v1/transfers/" + TRANSFER_ID)))
                .andExpect(header().string("X-Correlation-ID", CORRELATION_ID.toString()))
                .andExpect(jsonPath("$.id").value(TRANSFER_ID.toString()))
                .andExpect(jsonPath("$.source_sheba").value("IR120990000000000000000001"))
                .andExpect(jsonPath("$.destination_sheba").value("IR330990000000000000000002"))
                .andExpect(jsonPath("$.source_account_number").doesNotExist())
                .andExpect(jsonPath("$.dest_account_number").doesNotExist())
                .andExpect(jsonPath("$.amount").value(250000))
                .andExpect(jsonPath("$.currency").value("IRR"))
                .andExpect(jsonPath("$.status").value("RISK_CHECKING"));

        verify(transferService).createTransfer(
                new TransferService.CreateTransferRequest(
                        null, null, null, 250000L, "IRR", "test transfer",
                        "IR120990000000000000000001", "IR330990000000000000000002"),
                "idem-001",
                CORRELATION_ID,
                "customer-token",
                OWNER_ID);
    }

    @Test
    void createTransferIgnoresClientSuppliedOwnerStatusAndBalanceFields() throws Exception {
        when(transferService.createTransfer(
                any(), eq("idem-mass-assignment"), eq(CORRELATION_ID), eq("customer-token"), eq(OWNER_ID)))
                .thenReturn(sampleTransfer());

        mockMvc.perform(post("/api/v1/transfers")
                        .header("Idempotency-Key", "idem-mass-assignment")
                        .header("X-Correlation-ID", CORRELATION_ID.toString())
                        .header("Authorization", "Bearer customer-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "source_account_number": "1234567890",
                                  "dest_account_number": "0987654321",
                                  "source_sheba": "IR120990000000000000000001",
                                  "destination_sheba": "IR330990000000000000000002",
                                  "amount": 250000,
                                  "currency": "IRR",
                                  "description": "mass assignment attempt",
                                  "owner_id": "0192f5a0-9999-7aaa-8bbb-0123456789ab",
                                  "status": "COMPLETED",
                                  "balance": 999999999
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("RISK_CHECKING"));

        verify(transferService).createTransfer(
                new TransferService.CreateTransferRequest(
                        null, null, null, 250000L, "IRR", "mass assignment attempt",
                        "IR120990000000000000000001", "IR330990000000000000000002"),
                "idem-mass-assignment",
                CORRELATION_ID,
                "customer-token",
                OWNER_ID);
    }

    @Test
    void createTransferRejectsMissingCustomerBearerToken() throws Exception {

        mockMvc.perform(post("/api/v1/transfers")
                        .header("Idempotency-Key", "missing-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validInternalTransferJson()))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        verify(transferService, never()).createTransfer(any(), anyString(), any(), anyString(), any());
    }

    @Test
    void createTransferRejectsCustomerTokenRejectedByS1() throws Exception {

        doThrow(new S1CustomerIdentityResolver.AuthenticationException())
                .when(identityResolver)
                .authenticate(eq("Bearer invalid-customer-token"), anyString());

        mockMvc.perform(post("/api/v1/transfers")
                        .header("Idempotency-Key", "owner-missing")
                        .header("Authorization", "Bearer invalid-customer-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validInternalTransferJson()))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        verify(transferService, never()).createTransfer(
                any(), anyString(), any(), anyString(), any());
    }

    @Test
    void createTransferUsesOneCustomerTokenForS3AndS1() throws Exception {
        Transfer transfer = sampleTransfer();

        when(transferService.createTransfer(
                any(), eq("idem-legacy"), eq(CORRELATION_ID), eq("customer-token"),
                eq(OWNER_ID))).thenReturn(transfer);

        mockMvc.perform(post("/api/v1/transfers")
                        .header("Idempotency-Key", "idem-legacy")
                        .header("X-Correlation-ID", CORRELATION_ID.toString())
                        .header("Authorization", "Bearer customer-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validInternalTransferJson()))
                .andExpect(status().isCreated());

        verify(transferService).createTransfer(
                any(), eq("idem-legacy"), eq(CORRELATION_ID), eq("customer-token"),
                eq(OWNER_ID));
    }

    @Test
    void createTransferRejectsMissingIdempotencyKey() throws Exception {
        mockMvc.perform(post("/api/v1/transfers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validInternalTransferJson()))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void createTransferRejectsInvalidRequestBody() throws Exception {
        mockMvc.perform(post("/api/v1/transfers")
                        .header("Idempotency-Key", "idem-002")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "source_account_number": "12AB",
                                  "dest_account_number": "0987654321",
                                  "amount": -10
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void createTransferRejectsMalformedCorrelationId() throws Exception {
        mockMvc.perform(post("/api/v1/transfers")
                        .header("Idempotency-Key", "idem-003")
                        .header("Authorization", "Bearer customer-token")
                        .header("X-Correlation-ID", "not-a-uuid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validInternalTransferJson()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void transferDetailAndEventsRequireS1CustomerAuthentication() throws Exception {

        mockMvc.perform(get("/api/v1/transfers/{id}", TRANSFER_ID))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1/transfers/{id}/events", TRANSFER_ID))
                .andExpect(status().isUnauthorized());

        verify(transferService, never()).getTransfer(any());
        verify(transferService, never()).getTransferEvents(any(), any(), any());
    }

    @Test
    void listTransfersRequiresAnAuthenticatedOwnerAndReturnsCursorPage() throws Exception {
        TransferHistoryFilter filter = new TransferHistoryFilter(null, null, Set.of());

        when(transferService.getTransferHistory(eq(OWNER_ID), eq(filter), org.mockito.ArgumentMatchers.isNull(), eq(10)))
                .thenReturn(new TransferHistoryPage<>(List.of(sampleTransfer()), "next-cursor"));

        mockMvc.perform(get("/api/v1/transfers")
                        .header("Authorization", "Bearer owner-token")
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(TRANSFER_ID.toString()))
                .andExpect(jsonPath("$.next_cursor").value("next-cursor"));

        verify(transferService).getTransferHistory(
                OWNER_ID, filter, null, 10);
    }

    @Test
    void listTransfersFailsClosedWhenOwnerAuthenticationIsDisabled() throws Exception {

        mockMvc.perform(get("/api/v1/transfers"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        verify(transferService, never()).getTransferHistory(
                any(), any(), anyString(), any());
    }

    @Test
    void getTransferReturnsTransferDto() throws Exception {

        when(transferService.getTransfer(TRANSFER_ID, OWNER_ID)).thenReturn(sampleTransfer());

        mockMvc.perform(get("/api/v1/transfers/{id}", TRANSFER_ID)
                        .header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(TRANSFER_ID.toString()))
                .andExpect(jsonPath("$.source_sheba").value("IR120990000000000000000001"))
                .andExpect(jsonPath("$.destination_sheba").value("IR330990000000000000000002"))
                .andExpect(jsonPath("$.is_internal").value(true));
    }

    @Test
    void getTransferMapsMissingResourceTo404Problem() throws Exception {

        when(transferService.getTransfer(TRANSFER_ID, OWNER_ID))
                .thenThrow(new NoSuchElementException("Transfer not found: " + TRANSFER_ID));

        mockMvc.perform(get("/api/v1/transfers/{id}", TRANSFER_ID)
                        .header("Authorization", "Bearer owner-token"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void getTransferEventsPassesPaginationParametersAndReturnsPage() throws Exception {
        TransferService.TransferEventDto event = new TransferService.TransferEventDto(
                UUID.fromString("0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c31"),
                TRANSFER_ID,
                "CREATED",
                "{}",
                OffsetDateTime.parse("2026-11-08T10:15:30Z"));

        when(transferService.getTransferEvents(TRANSFER_ID, "cursor-1", 10, OWNER_ID))
                .thenReturn(new TransferService.EventPage(List.of(event), "cursor-2"));

        mockMvc.perform(get("/api/v1/transfers/{id}/events", TRANSFER_ID)
                        .header("Authorization", "Bearer owner-token")
                        .param("cursor", "cursor-1")
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].eventType").value("CREATED"))
                .andExpect(jsonPath("$.next_cursor").value("cursor-2"));

        verify(transferService).getTransferEvents(TRANSFER_ID, "cursor-1", 10, OWNER_ID);
    }

    @Test
    void listTransfersAcceptsDedicatedS6ServiceTokenWithoutCallingS1() throws Exception {
        when(serviceTokenValidator.matchesS6ServiceToken("Bearer s6-reconciliation-token")).thenReturn(true);
        when(transferService.getTransferHistoryForService(any(TransferHistoryFilter.class), isNull(), eq(10)))
                .thenReturn(new TransferHistoryPage<>(List.of(), null));

        mockMvc.perform(get("/api/v1/transfers")
                        .header("Authorization", "Bearer s6-reconciliation-token")
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray());

        verify(transferService).getTransferHistoryForService(any(TransferHistoryFilter.class), isNull(), eq(10));
        verify(identityResolver, never()).authenticate(any(), any());
    }

    @Test
    void listTransfersAndEventsRejectOutOfRangeLimitWith400BeforeCallingService() throws Exception {
        for (String invalidLimit : List.of("0", "-1", "201", "100000")) {
            mockMvc.perform(get("/api/v1/transfers")
                            .header("Authorization", "Bearer owner-token")
                            .param("limit", invalidLimit))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

            mockMvc.perform(get("/api/v1/transfers/{id}/events", TRANSFER_ID)
                            .header("Authorization", "Bearer owner-token")
                            .param("limit", invalidLimit))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }

        verify(transferService, never()).getTransferHistory(any(), any(), any(), any());
        verify(transferService, never()).getTransferEvents(any(), any(), any(), any());
    }

    @Test
    void createTransferRejectsEveryBoundaryAndCrossFieldViolationBeforeCallingService() throws Exception {
        List<String> invalidRequests = List.of(
                // Zero amount.
                """
                {"source_account_number":"1234567890","dest_account_number":"0987654321",
                 "amount":0,"currency":"IRR"}
                """,
                // Negative amount.
                """
                {"source_account_number":"1234567890","dest_account_number":"0987654321",
                 "amount":-1,"currency":"IRR"}
                """,
                // Decimal JSON number must not be coerced to an integer.
                """
                {"source_account_number":"1234567890","dest_account_number":"0987654321",
                 "amount":1.5,"currency":"IRR"}
                """,
                // JSON float literal with zero fraction must not be coerced to an integer.
                """
                {"source_account_number":"1234567890","dest_account_number":"0987654321",
                 "amount":10.0,"currency":"IRR"}
                """,
                // JSON string amount must not be coerced to an integer.
                """
                {"source_account_number":"1234567890","dest_account_number":"0987654321",
                 "amount":"1000","currency":"IRR"}
                """,
                // Integer token outside signed int64 range.
                """
                {"source_account_number":"1234567890","dest_account_number":"0987654321",
                 "amount":9223372036854775808,"currency":"IRR"}
                """,
                // Missing amount.
                """
                {"source_account_number":"1234567890","dest_account_number":"0987654321",
                 "currency":"IRR"}
                """,
                // Missing source account.
                """
                {"dest_account_number":"0987654321","amount":1,"currency":"IRR"}
                """,
                // Missing currency.
                """
                {"source_account_number":"1234567890","dest_account_number":"0987654321","amount":1}
                """,
                // Neither destination.
                """
                {"source_account_number":"1234567890","amount":1,"currency":"IRR"}
                """,
                // Both destinations.
                """
                {"source_account_number":"1234567890","dest_account_number":"0987654321",
                 "dest_iban":"IR123456789012345678901234","amount":1,"currency":"IRR"}
                """,
                // Same source and destination Sheba.
                """
                {"source_sheba":"IR120990000000000000000001","destination_sheba":"IR120990000000000000000001",
                 "amount":1,"currency":"IRR"}
                """,
                // Invalid internal destination Sheba format.
                """
                {"source_sheba":"IR120990000000000000000001","destination_sheba":"IR12AB",
                 "amount":1,"currency":"IRR"}
                """,
                // Invalid Iranian IBAN structure (not IR + 24 ASCII digits).
                """
                {"source_sheba":"IR120990000000000000000001","dest_iban":"IR1234",
                 "amount":1,"currency":"IRR"}
                """
        );

        int index = 0;
        for (String request : invalidRequests) {
            mockMvc.perform(post("/api/v1/transfers")
                            .header("Idempotency-Key", "invalid-" + index++)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(request))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }

        // Invalid HTTP requests must never enter orchestration, reservation, or persistence.
        verify(transferService, never()).createTransfer(any(), anyString(), any(), anyString());
    }

    private static String validInternalTransferJson() {
        return """
                {
                  "source_account_number": "1234567890",
                  "dest_account_number": "0987654321",
                  "source_sheba": "IR120990000000000000000001",
                  "destination_sheba": "IR330990000000000000000002",
                  "amount": 250000,
                  "currency": "IRR"
                }
                """;
    }

    private static Transfer sampleTransfer() {
        OffsetDateTime now = OffsetDateTime.parse("2026-11-08T10:15:30Z");
        return new Transfer(
                TRANSFER_ID,
                null,
                null,
                null,
                null,
                null,
                250000L,
                "IRR",
                TransferStatus.RISK_CHECKING,
                true,
                "test transfer",
                "idem-001",
                CORRELATION_ID,
                "request-hash",
                null,
                null,
                null,
                now,
                now,
                1L,
                null,
                null,
                null,
                null,
                null,
                "IR120990000000000000000001",
                "IR330990000000000000000002");
    }
}
