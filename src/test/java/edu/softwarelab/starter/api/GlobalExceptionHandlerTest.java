package edu.softwarelab.starter.api;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edu.softwarelab.starter.config.CorrelationIdFilter;
import edu.softwarelab.starter.integration.s1.S1AccountClient;
import java.sql.SQLException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.TransactionSystemException;
import edu.softwarelab.starter.integration.s1.S1TransferAccountCheckService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class GlobalExceptionHandlerTest {
    private static final String TEST_CORRELATION_ID = "462f4cc8-a7de-4dee-8b4f-d3cd606f1123";
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new ExceptionTestController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new CorrelationIdFilter())
                .build();
    }

    @Test
    void mapsLocalInputErrorToValidationProblemWithoutLeakingExceptionMessage() throws Exception {
        expectProblem("/test/validation", 400, "VALIDATION_ERROR",
                "Request contains invalid or incomplete fields");
    }

    @Test
    void mapsS1BusinessRejectionToForbiddenNotValidationError() throws Exception {
        expectProblem("/test/business-rejection", 403, "FORBIDDEN",
                "The transfer is not allowed for the supplied accounts or amount");
    }

    @Test
    void mapsRejectedS1RequestToDependencyFailureNotCallerValidation() throws Exception {
        expectProblem("/test/s1-request-rejected", 503, "SERVICE_UNAVAILABLE",
                "A required service could not process the request");
    }

    @Test
    void mapsS1AuthenticationFailureToUnauthorized() throws Exception {
        expectProblem("/test/s1-authentication", 401, "UNAUTHORIZED",
                "The customer authentication token was rejected");
    }

    @Test
    void mapsMissingS1SourceAccountToNotFound() throws Exception {
        expectProblem("/test/s1-source-not-found", 404, "NOT_FOUND",
                "The source account was not found");
    }

    @Test
    void mapsS1ConnectivityFailureToServiceUnavailable() throws Exception {
        expectProblem("/test/s1-unavailable", 503, "SERVICE_UNAVAILABLE",
                "A required service is temporarily unavailable");
    }

    @Test
    void mapsDatabaseUnavailableToRetryable503ForWebhookDelivery() throws Exception {
        expectProblem("/test/database-unavailable", 503, "SERVICE_UNAVAILABLE",
                "The operation could not be durably committed; retry the identical request");
    }

    @Test
    void mapsUniqueConstraintViolationToConflict() throws Exception {
        expectProblem("/test/unique-conflict", 409, "CONFLICT",
                "The operation conflicts with an existing resource or invariant");
    }

    @Test
    void mapsSerializationFailureToConflictAfterTransactionBoundary() throws Exception {
        expectProblem("/test/serialization-conflict", 409, "CONFLICT",
                "The transaction could not be completed because of concurrent database activity; retry the request");
    }

    @Test
    void mapsDeadlockToConflictAfterTransactionBoundary() throws Exception {
        expectProblem("/test/deadlock-conflict", 409, "CONFLICT",
                "The transaction could not be completed because of concurrent database activity; retry the request");
    }

    @Test
    void mapsUnknownTransactionCommitOutcomeToRetryable503() throws Exception {
        expectProblem("/test/transaction-outcome-unknown", 503, "SERVICE_UNAVAILABLE",
                "The operation could not be durably committed; retry the identical request");
    }

    @Test
    void mapsMissingS2HoldConfigurationToDependencyUnavailable() throws Exception {
        expectProblem("/test/s2-hold-unavailable", 503, "SERVICE_UNAVAILABLE",
                "The ledger Hold operation is temporarily unavailable");
    }

    @Test
    void mapsMissingS2RestConfigurationToDependencyUnavailable() throws Exception {
        expectProblem("/test/s2-rest-unavailable", 503, "SERVICE_UNAVAILABLE",
                "The ledger operation is temporarily unavailable");
    }

    @Test
    void mapsUnknownS2OutcomeToReconciliationRequired() throws Exception {
        expectProblem("/test/s2-outcome-unknown", 503, "SERVICE_UNAVAILABLE",
                "The ledger operation outcome could not be confirmed; reconcile the same idempotent operation before retrying");
    }

    @Test
    void mapsUnexpectedExceptionToSafeGenericProblem() throws Exception {
        expectProblem("/test/unexpected", 500, "INTERNAL_ERROR",
                "An unexpected error occurred");
    }

    private void expectProblem(String path, int statusCode, String code, String detail)
            throws Exception {
        mockMvc.perform(get(path).header(CorrelationIdFilter.HEADER_NAME, TEST_CORRELATION_ID))
                .andExpect(status().is(statusCode))
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.status").value(statusCode))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.detail").value(detail))
                .andExpect(jsonPath("$.correlation_id").value(TEST_CORRELATION_ID))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string(CorrelationIdFilter.HEADER_NAME, TEST_CORRELATION_ID))
                .andExpect(content().string(not(containsString("PRIVATE"))))
                .andExpect(content().string(not(containsString("IllegalStateException"))))
                .andExpect(content().string(not(containsString("SQLException"))));
    }

    @RestController
    static class ExceptionTestController {
        @GetMapping("/test/validation")
        void validation() {
            throw new IllegalArgumentException("PRIVATE SQL, token, or internal implementation detail");
        }

        @GetMapping("/test/business-rejection")
        void businessRejection() {
            throw new S1TransferAccountCheckService.TransferNotAllowedException(
                    "PRIVATE account eligibility details");
        }

        @GetMapping("/test/s1-request-rejected")
        void s1RequestRejected() {
            throw new S1AccountClient.S1RequestRejectedException(
                    "PRIVATE upstream response", new IllegalStateException("PRIVATE upstream body"));
        }

        @GetMapping("/test/s1-authentication")
        void s1Authentication() {
            throw new S1AccountClient.S1AuthenticationException("PRIVATE token detail",
                    new IllegalStateException("PRIVATE upstream body"));
        }

        @GetMapping("/test/s1-source-not-found")
        void s1SourceNotFound() {
            throw new S1AccountClient.S1SourceAccountNotFoundException("PRIVATE account detail",
                    new IllegalStateException("PRIVATE upstream body"));
        }

        @GetMapping("/test/s1-unavailable")
        void s1Unavailable() {
            throw new S1AccountClient.S1UnavailableException("PRIVATE host and port",
                    new IllegalStateException("PRIVATE network detail"));
        }

        @GetMapping("/test/database-unavailable")
        void databaseUnavailable() {
            throw new DataAccessResourceFailureException("PRIVATE database connection detail");
        }

        @GetMapping("/test/unique-conflict")
        void uniqueConflict() {
            throw new DataIntegrityViolationException("PRIVATE constraint detail",
                    new SQLException("duplicate key", "23505"));
        }

        @GetMapping("/test/serialization-conflict")
        void serializationConflict() {
            throw new DataAccessResourceFailureException("PRIVATE serialization detail",
                    new SQLException("serialization failure", "40001"));
        }

        @GetMapping("/test/deadlock-conflict")
        void deadlockConflict() {
            throw new DataAccessResourceFailureException("PRIVATE deadlock detail",
                    new SQLException("deadlock detected", "40P01"));
        }

        @GetMapping("/test/transaction-outcome-unknown")
        void transactionOutcomeUnknown() {
            throw new TransactionSystemException("PRIVATE commit detail",
                    new SQLException("commit outcome unknown", "08007"));
        }

        @GetMapping("/test/s2-hold-unavailable")
        void s2HoldUnavailable() {
            throw new edu.softwarelab.starter.integration.s2.S2RestHoldClient.S2HoldAuthenticationException(
                    503, new IllegalStateException("PRIVATE S2 credential detail"));
        }

        @GetMapping("/test/s2-rest-unavailable")
        void s2RestUnavailable() {
            throw new edu.softwarelab.starter.integration.s2.S2RestOperationsClient.S2RestAuthenticationException(
                    503, new IllegalStateException("PRIVATE S2 credential detail"));
        }

        @GetMapping("/test/s2-outcome-unknown")
        void s2OutcomeUnknown() {
            throw new edu.softwarelab.starter.integration.s2.S2RestOperationsClient.S2RestOutcomeUnknownException(
                    "PRIVATE S2 response detail");
        }
        @GetMapping("/test/unexpected")
        void unexpected() {
            throw new IllegalStateException("PRIVATE stack or database detail");
        }
    }
}
