package edu.softwarelab.starter.api;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.security.OperatorTokenValidator;
import edu.softwarelab.starter.security.ServiceTokenValidator.UnauthorizedServiceTokenException;
import edu.softwarelab.starter.service.OperatorReviewService;
import edu.softwarelab.starter.service.OperatorReviewService.EscalatedTransfer;
import edu.softwarelab.starter.service.OperatorReviewService.InvalidOperatorActionException;
import edu.softwarelab.starter.service.OperatorReviewService.OperatorActionResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = OperatorReviewController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class OperatorReviewControllerMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private OperatorReviewService operatorReviewService;

    @MockitoBean
    private OperatorTokenValidator operatorTokenValidator;

    @Test
    void listsEscalationsWithValidOperatorToken() throws Exception {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        when(operatorReviewService.listEscalations(20)).thenReturn(List.of(
                new EscalatedTransfer(id, TransferStatus.CLEARING, false,
                        "S5_INQUIRY_ESCALATED", now, "{\"reason\":\"MAX_ATTEMPTS_EXCEEDED\"}", 1)));

        mockMvc.perform(get("/api/v1/operator/escalations")
                        .param("limit", "20")
                        .header("Authorization", "Bearer valid-operator-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.items[0].transfer_id").value(id.toString()))
                .andExpect(jsonPath("$.items[0].latest_event_type").value("S5_INQUIRY_ESCALATED"));
    }

    @Test
    void rejectsUnauthorizedRequestBeforeCallingService() throws Exception {
        doThrow(new UnauthorizedServiceTokenException())
                .when(operatorTokenValidator).requireOperatorToken(null);

        mockMvc.perform(get("/api/v1/operator/escalations"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        verifyNoInteractions(operatorReviewService);
    }

    @Test
    void rejectsOutOfRangeLimitWith400() throws Exception {
        mockMvc.perform(get("/api/v1/operator/escalations")
                        .param("limit", "201")
                        .header("Authorization", "Bearer valid-operator-token"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        verifyNoInteractions(operatorReviewService);
    }

    @Test
    void retriesAndClosesEscalatedTransfers() throws Exception {
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        when(operatorReviewService.retryEscalatedTransfer(eq(id), eq("Retry after outage")))
                .thenReturn(new OperatorActionResult(id, "RETRY_QUEUED", TransferStatus.CLEARING,
                        "Retry after outage", now));
        when(operatorReviewService.closeEscalatedTransfer(eq(id), eq(TransferStatus.FAILED), eq("Hold expired")))
                .thenReturn(new OperatorActionResult(id, "CLOSED", TransferStatus.FAILED,
                        "Hold expired", now));

        mockMvc.perform(post("/api/v1/operator/escalations/{id}/retry", id)
                        .header("Authorization", "Bearer valid-operator-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Retry after outage\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.action").value("RETRY_QUEUED"));

        mockMvc.perform(post("/api/v1/operator/escalations/{id}/close", id)
                        .header("Authorization", "Bearer valid-operator-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"outcome\":\"FAILED\",\"reason\":\"Hold expired\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));

        verify(operatorReviewService).retryEscalatedTransfer(id, "Retry after outage");
        verify(operatorReviewService).closeEscalatedTransfer(id, TransferStatus.FAILED, "Hold expired");
    }

    @Test
    void mapsInvalidOperatorActionTo409Conflict() throws Exception {
        UUID id = UUID.randomUUID();
        when(operatorReviewService.retryEscalatedTransfer(eq(id), eq("Retry")))
                .thenThrow(new InvalidOperatorActionException("Already terminal"));

        mockMvc.perform(post("/api/v1/operator/escalations/{id}/retry", id)
                        .header("Authorization", "Bearer valid-operator-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Retry\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
    }
}
