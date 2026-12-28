package edu.softwarelab.starter.api;

import java.net.URI;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import edu.softwarelab.starter.integration.s1.S1AccountClient;
import edu.softwarelab.starter.integration.s1.S1ServiceTokenClient;
import edu.softwarelab.starter.integration.s1.S1TransferRecheckClient;
import edu.softwarelab.starter.integration.s1.S1TransferRecheckService;
import edu.softwarelab.starter.integration.s1.S1TransferAccountCheckService;
import edu.softwarelab.starter.service.TransferService.IdempotencyKeyReusedException;
import edu.softwarelab.starter.service.S4ManualRiskDecisionService;
import edu.softwarelab.starter.security.OwnerResolver;
import edu.softwarelab.starter.security.S1CustomerIdentityResolver;

/** Maps application and upstream exceptions to the public Problem Details contract. */
@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String PROBLEM_TYPE_BASE = "https://errors.labbank.example/problem";
    private static final MediaType PROBLEM_JSON = MediaType.parseMediaType("application/problem+json");

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ProblemDetail> handleIllegalArgument(IllegalArgumentException ex) {
        log.debug("Rejected invalid request");
        return problem(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Invalid request",
                "Request contains invalid or incomplete fields");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ProblemDetail> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        return problem(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Invalid request",
                "A request parameter has an invalid format");
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ProblemDetail> handleMissingHeader(MissingRequestHeaderException ex) {
        return problem(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Missing required header",
                ex.getHeaderName() + " header is required");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> handleUnreadableBody(HttpMessageNotReadableException ex) {
        return problem(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Invalid request body",
                "Request body is missing or is not valid JSON");
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(MethodArgumentNotValidException ex) {
        List<Map<String, String>> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> Map.of("field", error.getField(), "message",
                        error.getDefaultMessage() == null ? "Invalid value" : error.getDefaultMessage()))
                .toList();
        String detail = errors.stream().findFirst()
                .map(error -> error.get("field") + ": " + error.get("message"))
                .orElse("Validation failed");
        ResponseEntity<ProblemDetail> response = problem(HttpStatus.BAD_REQUEST,
                "VALIDATION_ERROR", "Invalid request", detail);
        response.getBody().setProperty("errors", errors);
        return response;
    }

    @ExceptionHandler(S1TransferAccountCheckService.TransferNotAllowedException.class)
    public ResponseEntity<ProblemDetail> handleTransferNotAllowed(
            S1TransferAccountCheckService.TransferNotAllowedException ex) {
        log.info("Transfer rejected by account eligibility rules");
        return problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "Transfer not allowed",
                "The transfer is not allowed for the supplied accounts or amount");
    }

    @ExceptionHandler(edu.softwarelab.starter.security.ServiceTokenValidator.UnauthorizedServiceTokenException.class)
    public ResponseEntity<ProblemDetail> handleInternalServiceAuthentication(
            edu.softwarelab.starter.security.ServiceTokenValidator.UnauthorizedServiceTokenException ignored) {
        return problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Service authentication failed",
                "A valid service Bearer token is required");
    }

    @ExceptionHandler(edu.softwarelab.starter.security.ServiceTokenValidator.ServiceTokenConfigurationException.class)
    public ResponseEntity<ProblemDetail> handleInternalServiceAuthenticationConfiguration(
            edu.softwarelab.starter.security.ServiceTokenValidator.ServiceTokenConfigurationException ex) {
        log.error("Internal service endpoint authentication is not configured");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Service authentication unavailable",
                "The internal service endpoint is not configured for authenticated access");
    }

    @ExceptionHandler(edu.softwarelab.starter.security.S5WebhookSignatureVerifier.UnauthorizedWebhookSignatureException.class)
    public ResponseEntity<ProblemDetail> handleS5WebhookAuthentication(
            edu.softwarelab.starter.security.S5WebhookSignatureVerifier.UnauthorizedWebhookSignatureException ignored) {
        return problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Webhook authentication failed",
                "A valid webhook signature is required");
    }

    @ExceptionHandler(edu.softwarelab.starter.security.S5WebhookSignatureVerifier.WebhookSignatureConfigurationException.class)
    public ResponseEntity<ProblemDetail> handleS5WebhookConfiguration(
            edu.softwarelab.starter.security.S5WebhookSignatureVerifier.WebhookSignatureConfigurationException ignored) {
        log.error("S5 to S3 webhook signing secret is not configured");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Webhook authentication unavailable",
                "The webhook receiver is not configured for authenticated access");
    }

    @ExceptionHandler(S1CustomerIdentityResolver.AuthenticationException.class)
    public ResponseEntity<ProblemDetail> handleS1CustomerAuthentication(
            S1CustomerIdentityResolver.AuthenticationException ignored) {
        return problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Authentication required",
                "A valid S1 customer access token is required");
    }

    @ExceptionHandler(OwnerResolver.AuthenticationException.class)
    public ResponseEntity<ProblemDetail> handleOwnerAuthentication(OwnerResolver.AuthenticationException ignored) {
        return problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Authentication required",
                "A valid owner Bearer token is required");
    }

    @ExceptionHandler(OwnerResolver.ConfigurationException.class)
    public ResponseEntity<ProblemDetail> handleOwnerAuthenticationConfiguration(
            OwnerResolver.ConfigurationException ex) {
        log.error("Owner authentication is enabled without a valid S1 JWKS/issuer configuration");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Authentication unavailable",
                "Owner authentication is not configured");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s1.S1JwksClient.JwksUnavailableException.class)
    public ResponseEntity<ProblemDetail> handleS1JwksUnavailable(
            edu.softwarelab.starter.integration.s1.S1JwksClient.JwksUnavailableException ex) {
        log.error("S1 public signing keys could not be retrieved; owner authentication fails closed");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Authentication unavailable",
                "The trusted identity provider is temporarily unavailable");
    }

    @ExceptionHandler(S1TransferAccountCheckService.OwnerIdentityMismatchException.class)
    public ResponseEntity<ProblemDetail> handleOwnerIdentityMismatch(
            S1TransferAccountCheckService.OwnerIdentityMismatchException ignored) {
        return problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Authentication failed",
                "The supplied customer credential is not bound to the authenticated owner");
    }

    @ExceptionHandler(S1AccountClient.S1AuthenticationException.class)
    public ResponseEntity<ProblemDetail> handleS1Authentication(S1AccountClient.S1AuthenticationException ex) {
        log.warn("S1 rejected the customer authentication token");
        return problem(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Authentication failed",
                "The customer authentication token was rejected");
    }

    @ExceptionHandler(S1AccountClient.S1SourceAccountNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleS1SourceNotFound(S1AccountClient.S1SourceAccountNotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, "NOT_FOUND", "Source account not found", "The source account was not found");
    }

    @ExceptionHandler(S1AccountClient.S1RequestRejectedException.class)
    public ResponseEntity<ProblemDetail> handleS1RequestRejected(S1AccountClient.S1RequestRejectedException ex) {
        log.error("S1 rejected the transfer-check request");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Upstream service unavailable",
                "A required service could not process the request");
    }

    @ExceptionHandler(S1AccountClient.S1TimeoutException.class)
    public ResponseEntity<ProblemDetail> handleS1Timeout(S1AccountClient.S1TimeoutException ex) {
        log.warn("S1 transfer-check exceeded the configured timeout");
        return problem(HttpStatus.GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT", "Upstream timeout",
                "The account-check dependency did not respond before the deadline");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4TimeoutException.class)
    public ResponseEntity<ProblemDetail> handleS4Timeout(
            edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4TimeoutException ex) {
        log.warn("S4 risk assessment exceeded the configured timeout");
        return problem(HttpStatus.GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT", "Upstream timeout",
                "The risk dependency did not respond before the deadline");
    }

    @ExceptionHandler(S1AccountClient.S1UnavailableException.class)
    public ResponseEntity<ProblemDetail> handleS1Unavailable(S1AccountClient.S1UnavailableException ex) {
        log.error("S1 transfer-check dependency is unavailable");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Upstream service unavailable",
                "A required service is temporarily unavailable");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4ConfigurationException.class)
    public ResponseEntity<ProblemDetail> handleS4Configuration(
            edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4ConfigurationException ignored) {
        log.error("S4 risk assessment capability is not configured");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Risk assessment unavailable",
                "The risk assessment dependency is not configured");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4UnavailableException.class)
    public ResponseEntity<ProblemDetail> handleS4Unavailable(
            edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4UnavailableException ignored) {
        log.warn("S4 risk assessment dependency is unavailable");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Risk assessment unavailable",
                "The risk assessment dependency is temporarily unavailable");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4AuthenticationException.class)
    public ResponseEntity<ProblemDetail> handleS4Authentication(
            edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4AuthenticationException ignored) {
        log.error("S4 rejected the configured service credentials");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Risk assessment unavailable",
                "The risk assessment dependency rejected its service identity");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4ForbiddenException.class)
    public ResponseEntity<ProblemDetail> handleS4Forbidden(
            edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4ForbiddenException ignored) {
        log.error("S4 service identity is missing the required permission");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Risk assessment unavailable",
                "The risk assessment dependency is not authorized for this operation");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4RequestRejectedException.class)
    public ResponseEntity<ProblemDetail> handleS4RequestRejected(
            edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4RequestRejectedException ignored) {
        log.error("S4 rejected the risk assessment request");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Risk assessment unavailable",
                "The risk assessment dependency could not process the request");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4NotFoundException.class)
    public ResponseEntity<ProblemDetail> handleS4NotFound(
            edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4NotFoundException ignored) {
        return problem(HttpStatus.NOT_FOUND, "NOT_FOUND", "Risk assessment not found",
                "The requested risk assessment was not found");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4ConflictException.class)
    public ResponseEntity<ProblemDetail> handleS4Conflict(
            edu.softwarelab.starter.integration.s4.S4RiskAssessmentClient.S4ConflictException ignored) {
        return problem(HttpStatus.CONFLICT, "CONFLICT", "Risk assessment conflict",
                "The risk assessment request conflicts with an existing idempotent operation");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s2.S2RestHoldClient.S2HoldAuthenticationException.class)
    public ResponseEntity<ProblemDetail> handleS2HoldAuthentication(
            edu.softwarelab.starter.integration.s2.S2RestHoldClient.S2HoldAuthenticationException ignored) {
        log.error("S2 REST Hold capability is not configured or its service identity was rejected");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Ledger unavailable",
                "The ledger Hold operation is temporarily unavailable");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s2.S2RestOperationsClient.S2RestAuthenticationException.class)
    public ResponseEntity<ProblemDetail> handleS2RestAuthentication(
            edu.softwarelab.starter.integration.s2.S2RestOperationsClient.S2RestAuthenticationException ignored) {
        log.error("S2 REST operation capability is not configured or its service identity was rejected");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Ledger unavailable",
                "The ledger operation is temporarily unavailable");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s2.S2RestOperationsClient.S2RestOutcomeUnknownException.class)
    public ResponseEntity<ProblemDetail> handleS2RestOutcomeUnknown(
            edu.softwarelab.starter.integration.s2.S2RestOperationsClient.S2RestOutcomeUnknownException ignored) {
        log.warn("S2 REST operation outcome could not be confirmed; reconciliation is required");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Ledger outcome unavailable",
                "The ledger operation outcome could not be confirmed; reconcile the same idempotent operation before retrying");
    }

    @ExceptionHandler(edu.softwarelab.starter.integration.s2.S2RestHoldClient.S2HoldOutcomeUnknownException.class)
    public ResponseEntity<ProblemDetail> handleS2HoldOutcomeUnknown(
            edu.softwarelab.starter.integration.s2.S2RestHoldClient.S2HoldOutcomeUnknownException ignored) {
        log.warn("S2 REST Hold outcome could not be confirmed; reconciliation is required");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Ledger outcome unavailable",
                "The ledger Hold outcome could not be confirmed; reconcile the same idempotent operation before retrying");
    }

    @ExceptionHandler(S1ServiceTokenClient.ConfigurationException.class)
    public ResponseEntity<ProblemDetail> handleS1RecheckConfiguration(
            S1ServiceTokenClient.ConfigurationException ignored) {
        log.error("S1 service-to-service revalidation is required but its credentials are not configured");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Revalidation unavailable",
                "A required account revalidation dependency is not configured");
    }

    @ExceptionHandler(S1ServiceTokenClient.ServiceUnavailableException.class)
    public ResponseEntity<ProblemDetail> handleS1ServiceTokenUnavailable(
            S1ServiceTokenClient.ServiceUnavailableException ignored) {
        log.error("S1 service-token endpoint is unavailable or rejected the configured client");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Revalidation unavailable",
                "A required account revalidation dependency is temporarily unavailable");
    }

    @ExceptionHandler(S1TransferRecheckClient.ServiceUnavailableException.class)
    public ResponseEntity<ProblemDetail> handleS1TransferRecheckUnavailable(
            S1TransferRecheckClient.ServiceUnavailableException ignored) {
        log.error("S1 transfer-recheck endpoint is unavailable or returned an incomplete response");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Revalidation unavailable",
                "A required account revalidation dependency is temporarily unavailable");
    }

    @ExceptionHandler(S1TransferRecheckService.ConfigurationException.class)
    public ResponseEntity<ProblemDetail> handleS1RecheckRequiredButDisabled(
            S1TransferRecheckService.ConfigurationException ignored) {
        log.error("S1 revalidation cannot be skipped while Owner authentication is enabled");
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Revalidation unavailable",
                "Required account revalidation is not configured");
    }

    @ExceptionHandler(S4ManualRiskDecisionService.IdempotencyKeyReusedException.class)
    public ResponseEntity<ProblemDetail> handleS4DeliveryKeyReused(
            S4ManualRiskDecisionService.IdempotencyKeyReusedException ex) {
        return problem(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "Idempotency key reused",
                "The delivery id was already used with a different callback payload");
    }

    @ExceptionHandler(edu.softwarelab.starter.domain.TransferRepository.EventIdReusedException.class)
    public ResponseEntity<ProblemDetail> handleWebhookEventIdReused(
            edu.softwarelab.starter.domain.TransferRepository.EventIdReusedException ex) {
        return problem(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "Webhook event id reused",
                "The event id was already used with a different transfer or payload");
    }

    @ExceptionHandler(edu.softwarelab.starter.service.OperatorReviewService.InvalidOperatorActionException.class)
    public ResponseEntity<ProblemDetail> handleInvalidOperatorAction(
            edu.softwarelab.starter.service.OperatorReviewService.InvalidOperatorActionException ex) {
        return problem(HttpStatus.CONFLICT, "CONFLICT", "Invalid operator action", ex.getMessage());
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    public ResponseEntity<ProblemDetail> handleIdempotencyKeyReused(IdempotencyKeyReusedException ex) {
        return problem(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "Idempotency key reused",
                "The idempotency key was already used for a different request");
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ProblemDetail> handleDatabaseFailure(DataAccessException ex) {
        return databaseProblem(ex);
    }

    @ExceptionHandler(TransactionSystemException.class)
    public ResponseEntity<ProblemDetail> handleTransactionOutcomeUnknown(TransactionSystemException ex) {
        return databaseProblem(ex);
    }

    private ResponseEntity<ProblemDetail> databaseProblem(Throwable error) {
        String sqlState = sqlState(error);
        if ("23505".equals(sqlState)) {
            log.info("Database uniqueness conflict rejected with SQLSTATE 23505");
            return problem(HttpStatus.CONFLICT, "CONFLICT", "Concurrent request conflict",
                    "The operation conflicts with an existing resource or invariant");
        }
        if ("40001".equals(sqlState) || "40P01".equals(sqlState)) {
            log.warn("Database transaction conflict exhausted retry boundary sql_state={}", sqlState);
            return problem(HttpStatus.CONFLICT, "CONFLICT", "Concurrent transaction conflict",
                    "The transaction could not be completed because of concurrent database activity; retry the request");
        }
        log.error("Database operation failed sql_state={} exception_type={}", sqlState == null ? "-" : sqlState, error == null ? "unknown" : error.getClass().getSimpleName());
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "Service unavailable",
                "The operation could not be durably committed; retry the identical request");
    }

    private static String sqlState(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof SQLException sqlException && sqlException.getSQLState() != null)
                return sqlException.getSQLState();
            if (current.getCause() == current) break;
        }
        return null;
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<ProblemDetail> handleNotFound(NoSuchElementException ex) {
        return problem(HttpStatus.NOT_FOUND, "NOT_FOUND", "Resource not found", "The requested resource was not found");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleGeneric(Exception ex, WebRequest req) {
        // Do not serialize exception messages or causes: HTTP/database exceptions may carry request data.
        log.error("Unhandled exception type={} correlation_id={}",
                ex.getClass().getSimpleName(), MDC.get("correlationId"));
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Internal server error",
                "An unexpected error occurred");
    }

    private ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String title, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setType(URI.create(PROBLEM_TYPE_BASE + "/" + code.toLowerCase()));
        pd.setTitle(title);
        pd.setProperty("code", code);
        pd.setProperty("correlation_id", currentCorrelationId());
        log.warn("problem status={} code={} correlation_id={}", status.value(), code,
                pd.getProperties().get("correlation_id"));
        return ResponseEntity.status(status).contentType(PROBLEM_JSON).body(pd);
    }

    private static String currentCorrelationId() {
        String fromMdc = MDC.get("correlation_id");
        return fromMdc != null && !fromMdc.isBlank() ? fromMdc : UUID.randomUUID().toString();
    }
}
