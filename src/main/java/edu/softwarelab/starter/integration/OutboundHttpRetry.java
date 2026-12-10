package edu.softwarelab.starter.integration;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Bounded retry policy for outbound HTTP calls whose semantics permit replay.
 * Connection/read failures, HTTP 408/429, and all 5xx responses are transient.
 * Callers must ensure that POST operations carry a stable Idempotency-Key.
 */
public final class OutboundHttpRetry {
    private static final Logger log = LoggerFactory.getLogger(OutboundHttpRetry.class);
    private static final long[] BACKOFF_CEILINGS_MS = {200L, 400L};

    private OutboundHttpRetry() { }

    public static <T> T execute(String destination, String correlationId,
                                int maxAttempts, Supplier<T> request) {
        if (maxAttempts < 1 || maxAttempts > 3) {
            throw new IllegalArgumentException("maxAttempts must be between 1 and 3");
        }
        RuntimeException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                T result = request.get();
                log.info("upstream_request destination={} attempt={} result=success correlation_id={}",
                        destination, attempt, safeCorrelation(correlationId));
                return result;
            } catch (RuntimeException ex) {
                last = ex;
                int status = httpStatus(ex);
                boolean retryable = isRetryable(ex);
                log.warn("upstream_request destination={} attempt={} result={} status={} retryable={} correlation_id={}",
                        destination, attempt, status == 0 ? "transport_error" : "http_error",
                        status == 0 ? "-" : status, retryable, safeCorrelation(correlationId));
                if (!retryable || attempt == maxAttempts) throw ex;
                sleepWithFullJitter(BACKOFF_CEILINGS_MS[Math.min(attempt - 1,
                        BACKOFF_CEILINGS_MS.length - 1)]);
            }
        }
        throw last == null ? new IllegalStateException("Retry loop exited without a result") : last;
    }

    public static boolean isRetryable(Throwable error) {
        if (error instanceof RestClientResponseException response) {
            int status = response.getStatusCode().value();
            return status == 408 || status == 429 || (status >= 500 && status <= 599);
        }
        return error instanceof ResourceAccessException;
    }

    public static boolean isTimeout(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 12; depth++, current = current.getCause()) {
            if (current instanceof SocketTimeoutException
                    || current instanceof HttpTimeoutException
                    || current instanceof TimeoutException) return true;
            String message = current.getMessage();
            if (message != null) {
                String normalized = message.toLowerCase(java.util.Locale.ROOT);
                if (normalized.contains("timed out") || normalized.contains("timeout")) return true;
            }
        }
        return false;
    }

    private static int httpStatus(Throwable error) {
        return error instanceof RestClientResponseException response
                ? response.getStatusCode().value() : 0;
    }

    private static void sleepWithFullJitter(long ceilingMs) {
        long delay = ThreadLocalRandom.current().nextLong(ceilingMs + 1);
        if (delay == 0) return;
        try {
            Thread.sleep(delay);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RetryInterruptedException("Interrupted during outbound retry backoff", ex);
        }
    }

    private static String safeCorrelation(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    public static final class RetryInterruptedException extends RuntimeException {
        public RetryInterruptedException(String message, Throwable cause) { super(message, cause); }
    }
}
