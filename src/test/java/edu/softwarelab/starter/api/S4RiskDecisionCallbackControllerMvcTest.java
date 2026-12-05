package edu.softwarelab.starter.api;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.UUID;

import edu.softwarelab.starter.service.S4ManualRiskDecisionService;
import edu.softwarelab.starter.integration.s4.S4CallbackJwtVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = S4RiskDecisionCallbackController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class S4RiskDecisionCallbackControllerMvcTest {

    private static final UUID TRANSFER_ID =
            UUID.fromString("0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b");
    private static final UUID DELIVERY_ID =
            UUID.fromString("0192f5a0-7777-7aaa-8bbb-0123456789ab");
    private static final UUID DECISION_ID =
            UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f");
    private static final String CORRELATION_ID =
            "f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private S4ManualRiskDecisionService service;

    @MockitoBean
    private S4CallbackJwtVerifier callbackJwtVerifier;

    @Test
    void acceptsFinalApprovedDecisionAndReturns200() throws Exception {
        when(service.receive(eq(TRANSFER_ID), eq(DELIVERY_ID), any(), eq(CORRELATION_ID)))
                .thenReturn(S4ManualRiskDecisionService.Outcome.APPLIED);

        mockMvc.perform(post("/api/v1/transfers/{transactionId}/risk-decision", TRANSFER_ID)
                        .header("Authorization", "Bearer callback-token")
                        .header("Idempotency-Key", DELIVERY_ID.toString())
                        .header("X-Correlation-ID", CORRELATION_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("APPROVE")))
                .andExpect(status().isOk())
                .andExpect(content().string(""));

        verify(service).receive(eq(TRANSFER_ID), eq(DELIVERY_ID), any(), eq(CORRELATION_ID));
    }

    @Test
    void returns503WhenInitialAssessmentHasNotYetBeenCommitted() throws Exception {
        when(service.receive(eq(TRANSFER_ID), eq(DELIVERY_ID), any(), eq(CORRELATION_ID)))
                .thenReturn(S4ManualRiskDecisionService.Outcome.NOT_READY);

        mockMvc.perform(post("/api/v1/transfers/{transactionId}/risk-decision", TRANSFER_ID)
                        .header("Authorization", "Bearer callback-token")
                        .header("Idempotency-Key", DELIVERY_ID.toString())
                        .header("X-Correlation-ID", CORRELATION_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("APPROVE")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.correlation_id").value(CORRELATION_ID));
    }

    @Test
    void returns409ProblemForLateOrConflictingDecision() throws Exception {
        when(service.receive(eq(TRANSFER_ID), eq(DELIVERY_ID), any(), eq(CORRELATION_ID)))
                .thenReturn(S4ManualRiskDecisionService.Outcome.LATE);

        mockMvc.perform(post("/api/v1/transfers/{transactionId}/risk-decision", TRANSFER_ID)
                        .header("Authorization", "Bearer callback-token")
                        .header("Idempotency-Key", DELIVERY_ID.toString())
                        .header("X-Correlation-ID", CORRELATION_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("APPROVE")))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("REVIEW_EXPIRED"));
    }

    @Test
    void rejectsPathBodyTransactionMismatch() throws Exception {
        String wrongTransaction = body("APPROVE").replace(
                TRANSFER_ID.toString(), "0192f5a0-1111-7aaa-8bbb-0123456789ab");

        mockMvc.perform(post("/api/v1/transfers/{transactionId}/risk-decision", TRANSFER_ID)
                        .header("Idempotency-Key", DELIVERY_ID.toString())
                        .header("X-Correlation-ID", CORRELATION_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(wrongTransaction))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        verifyNoInteractions(service);
    }

    @Test
    void requiresUuidV7DeliveryId() throws Exception {
        mockMvc.perform(post("/api/v1/transfers/{transactionId}/risk-decision", TRANSFER_ID)
                        .header("Idempotency-Key", "0192f5a0-7777-4aaa-8bbb-0123456789ab")
                        .header("X-Correlation-ID", CORRELATION_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("APPROVE")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        verifyNoInteractions(service);
    }

    private static String body(String decision) {
        return """
                {
                  "decision_id": "%s",
                  "transaction_id": "%s",
                  "decision": "%s",
                  "evaluated_at": "2026-12-05T10:15:00Z",
                  "reasons": [{"code":"MANUAL_%s","message":"Operator final decision"}]
                }
                """.formatted(DECISION_ID, TRANSFER_ID, decision, decision);
    }
}
