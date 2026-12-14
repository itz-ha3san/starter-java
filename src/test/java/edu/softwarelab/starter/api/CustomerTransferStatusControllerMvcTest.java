package edu.softwarelab.starter.api;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DataAccessResourceFailureException;

import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import edu.softwarelab.starter.security.OwnerResolver;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = CustomerTransferStatusController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class CustomerTransferStatusControllerMvcTest {
    @Autowired MockMvc mockMvc;
    @MockitoBean TransferRepository transferRepository;
    @MockitoBean OwnerResolver ownerResolver;

    private static final UUID ID = UUID.fromString("0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11");
    private static final UUID OWNER = UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ab");
    private static final UUID OTHER = UUID.fromString("0192f5a0-5555-7aaa-8bbb-0123456789ac");

    @Test
    void returnsCustomerSafeStatusForOwner() throws Exception {
        when(ownerResolver.resolveOwnerId("Bearer token")).thenReturn(Optional.of(OWNER));
        when(transferRepository.findByIdAndOwnerId(ID, OWNER))
                .thenReturn(Optional.of(transfer(TransferStatus.SETTLED)));

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", ID)
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(ID.toString()))
                .andExpect(jsonPath("$.amount").value(2500000))
                .andExpect(jsonPath("$.currency").value("IRR"))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.is_final").value(true))
                .andExpect(jsonPath("$.risk_score").doesNotExist())
                .andExpect(jsonPath("$.risk_decision").doesNotExist());

        verify(transferRepository).findByIdAndOwnerId(ID, OWNER);
        verify(transferRepository, never()).findById(ID);
    }

    @Test
    void missingOrInvalidBearerTokenIsUnauthorized() throws Exception {
        when(ownerResolver.resolveOwnerId(null)).thenThrow(new OwnerResolver.AuthenticationException());

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", ID))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        verifyNoInteractions(transferRepository);
    }

    @Test
    void anotherOwnersTransferIsIndistinguishableFromMissingTransfer() throws Exception {
        when(ownerResolver.resolveOwnerId("Bearer token")).thenReturn(Optional.of(OTHER));
        when(transferRepository.findByIdAndOwnerId(ID, OTHER)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", ID)
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void missingTransferReturnsSameNotFoundContractAsCrossOwnerTransfer() throws Exception {
        when(ownerResolver.resolveOwnerId("Bearer token")).thenReturn(Optional.of(OWNER));
        when(transferRepository.findByIdAndOwnerId(ID, OWNER)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", ID)
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value("The requested resource was not found"));
    }

    @Test
    void malformedTransferIdIsRejectedAsBadRequestWithoutRepositoryAccess() throws Exception {
        when(ownerResolver.resolveOwnerId("Bearer token")).thenReturn(Optional.of(OWNER));

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", "not-a-uuid")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.detail").value("A request parameter has an invalid format"));

        verifyNoInteractions(transferRepository);
    }

    @Test
    void databaseFailureReturnsSafeServiceUnavailableProblem() throws Exception {
        when(ownerResolver.resolveOwnerId("Bearer token")).thenReturn(Optional.of(OWNER));
        when(transferRepository.findByIdAndOwnerId(ID, OWNER))
                .thenThrow(new DataAccessResourceFailureException("sensitive database connection details"));

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", ID)
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail")
                        .value("The operation could not be durably committed; retry the identical request"))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("sensitive database connection details"))));
    }

    @Test
    void rawInternalFailureReasonIsNeverExposedToCustomer() throws Exception {
        when(ownerResolver.resolveOwnerId("Bearer token")).thenReturn(Optional.of(OWNER));
        when(transferRepository.findByIdAndOwnerId(ID, OWNER))
                .thenReturn(Optional.of(transfer(TransferStatus.FAILED, "SQL_PASSWORD_LEAK")));

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", ID)
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.is_final").value(true))
                .andExpect(jsonPath("$.reason_code").doesNotExist())
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("SQL_PASSWORD_LEAK"))));
    }

    @Test
    void allowlistedFailureReasonIsMappedWithoutExposingRawMessage() throws Exception {
        when(ownerResolver.resolveOwnerId("Bearer token")).thenReturn(Optional.of(OWNER));
        when(transferRepository.findByIdAndOwnerId(ID, OWNER))
                .thenReturn(Optional.of(transfer(TransferStatus.FAILED, "REVIEW_EXPIRED")));

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", ID)
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.reason_code").value("REVIEW_EXPIRED"))
                .andExpect(jsonPath("$.is_final").value(true));
    }

    @Test
    void reversedTransferIsFinalAndReportedAsReversed() throws Exception {
        when(ownerResolver.resolveOwnerId("Bearer token")).thenReturn(Optional.of(OWNER));
        when(transferRepository.findByIdAndOwnerId(ID, OWNER))
                .thenReturn(Optional.of(transfer(TransferStatus.REVERSED)));

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", ID)
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVERSED"))
                .andExpect(jsonPath("$.is_final").value(true));
    }

    @Test
    void manualReviewWithoutVerifiedReviewRecordRemainsUnknownAndNonFinal() throws Exception {
        when(ownerResolver.resolveOwnerId("Bearer token")).thenReturn(Optional.of(OWNER));
        when(transferRepository.findByIdAndOwnerId(ID, OWNER))
                .thenReturn(Optional.of(transfer(TransferStatus.RISK_MANUAL_REVIEW)));

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", ID)
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.is_final").value(false));
    }

    @Test
    void verifiedS4ManualReviewIsReportedAsUnderReviewAndNonFinal() throws Exception {
        when(ownerResolver.resolveOwnerId("Bearer token")).thenReturn(Optional.of(OWNER));
        when(transferRepository.findByIdAndOwnerId(ID, OWNER))
                .thenReturn(Optional.of(transferWithVerifiedReview()));

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", ID)
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNDER_REVIEW"))
                .andExpect(jsonPath("$.is_final").value(false));
    }

    @Test
    void compensationInProgressIsPendingAndNonFinal() throws Exception {
        when(ownerResolver.resolveOwnerId("Bearer token")).thenReturn(Optional.of(OWNER));
        when(transferRepository.findByIdAndOwnerId(ID, OWNER))
                .thenReturn(Optional.of(transfer(TransferStatus.COMPENSATING)));

        mockMvc.perform(get("/api/v1/customer/transfers/{id}/status", ID)
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.is_final").value(false));
    }

    private static Transfer transferWithVerifiedReview() {
        OffsetDateTime updated = OffsetDateTime.parse("2026-12-01T10:00:00Z");
        return new Transfer(ID, "1234567890", "0987654321", null, null, null,
                2_500_000L, "IRR", TransferStatus.RISK_MANUAL_REVIEW, true, null, "idem",
                UUID.randomUUID(), null, "REVIEW", null, null, updated, updated, 1L,
                OWNER, UUID.fromString("0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f"),
                "MANUAL_REVIEW", updated.plusHours(2), null);
    }

    private static Transfer transfer(TransferStatus status) {
        return transfer(status, null);
    }

    private static Transfer transfer(TransferStatus status, String failureReason) {
        OffsetDateTime updated = OffsetDateTime.parse("2026-12-01T10:00:00Z");
        return new Transfer(ID, "1234567890", "0987654321", null, null, null,
                2_500_000L, "IRR", status, true, null, "idem", UUID.randomUUID(),
                null, null, null, null, updated, updated, 1L, OWNER, null, null, null, failureReason);
    }
}
