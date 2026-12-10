package edu.softwarelab.starter.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

class OutboundHttpRetryTest {
    @Test
    void retriesTransient503AndStopsAfterThreeAttempts() {
        AtomicInteger calls = new AtomicInteger();
        String response = OutboundHttpRetry.execute("s4-test", "corr-1", 3, () -> {
            int attempt = calls.incrementAndGet();
            if (attempt < 3) throw new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE);
            return "ok";
        });
        assertEquals("ok", response);
        assertEquals(3, calls.get());
    }

    @Test
    void retriesAnyFiveHundredAndRequestTimeoutResponses() {
        for (var status : new HttpStatus[] {HttpStatus.INTERNAL_SERVER_ERROR, HttpStatus.REQUEST_TIMEOUT}) {
            AtomicInteger calls = new AtomicInteger();
            String response = OutboundHttpRetry.execute("s2-test", "corr-retry", 3, () -> {
                if (calls.incrementAndGet() == 1) {
                    if (status.is5xxServerError()) {
                        throw new HttpServerErrorException(status);
                    }
                    throw new HttpClientErrorException(status);
                }
                return "ok";
            });
            assertEquals("ok", response);
            assertEquals(2, calls.get());
        }
    }

    @Test
    void neverRetriesNonTransientFourHundredErrors() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(HttpClientErrorException.class, () -> OutboundHttpRetry.execute(
                "s4-test", "corr-2", 3, () -> {
                    calls.incrementAndGet();
                    throw new HttpClientErrorException(HttpStatus.BAD_REQUEST);
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void retriesConnectionFailuresButDoesNotExceedThreeAttempts() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(ResourceAccessException.class, () -> OutboundHttpRetry.execute(
                "s4-test", "corr-3", 3, () -> {
                    calls.incrementAndGet();
                    throw new ResourceAccessException("connection reset");
                }));
        assertEquals(3, calls.get());
    }

    @Test
    void classifiesSocketTimeoutAsTimeout() {
        assertTrue(OutboundHttpRetry.isTimeout(new ResourceAccessException(
                "Read timed out", new java.net.SocketTimeoutException("Read timed out"))));
    }
}
