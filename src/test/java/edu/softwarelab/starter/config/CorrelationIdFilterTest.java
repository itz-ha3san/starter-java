package edu.softwarelab.starter.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.ServletException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertTrue;

class CorrelationIdFilterTest {
    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void preservesIncomingNonUuidCorrelationId() throws ServletException, IOException {
        String incomingId = "upstream-request-123";

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CorrelationIdFilter.HEADER_NAME, incomingId);

        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> correlationIdDuringRequest = new AtomicReference<>();

        filter.doFilter(request, response, (servletRequest, servletResponse) ->
                correlationIdDuringRequest.set(MDC.get(CorrelationIdFilter.MDC_KEY)));

        assertEquals(incomingId, correlationIdDuringRequest.get());
        assertEquals(incomingId, response.getHeader(CorrelationIdFilter.HEADER_NAME));
        assertNull(MDC.get(CorrelationIdFilter.MDC_KEY));
    }

    @Test
    void preservesValidUuidCorrelationId() throws ServletException, IOException {
        String incomingId = "0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c21";

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CorrelationIdFilter.HEADER_NAME, incomingId);

        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> correlationIdDuringRequest = new AtomicReference<>();

        filter.doFilter(request, response, (servletRequest, servletResponse) ->
                correlationIdDuringRequest.set(MDC.get(CorrelationIdFilter.MDC_KEY)));

        assertEquals(incomingId, correlationIdDuringRequest.get());
        assertEquals(incomingId, response.getHeader(CorrelationIdFilter.HEADER_NAME));
        assertNull(MDC.get(CorrelationIdFilter.MDC_KEY));
    }

    @Test
    void generatesUuidWhenCorrelationIdIsMissing() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> correlationIdDuringRequest = new AtomicReference<>();

        filter.doFilter(request, response, (servletRequest, servletResponse) ->
                correlationIdDuringRequest.set(MDC.get(CorrelationIdFilter.MDC_KEY)));

        String generatedId = correlationIdDuringRequest.get();

        assertNotNull(generatedId);
        assertTrue(isValidUuid(generatedId));
        assertEquals(generatedId, response.getHeader(CorrelationIdFilter.HEADER_NAME));
        assertNull(MDC.get(CorrelationIdFilter.MDC_KEY));
    }

    private boolean isValidUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }
}