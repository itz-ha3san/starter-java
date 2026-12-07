package edu.softwarelab.starter.api;

import static org.junit.jupiter.api.Assertions.*;

import edu.softwarelab.starter.security.OwnerResolver;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

class GlobalExceptionHandlerOwnerAuthenticationTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test void mapsInvalidOwnerTokenToRfc9457Unauthorized() {
        ResponseEntity<ProblemDetail> response =
                handler.handleOwnerAuthentication(new OwnerResolver.AuthenticationException());
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertEquals(MediaType.APPLICATION_PROBLEM_JSON, response.getHeaders().getContentType());
        assertNotNull(response.getBody());
        assertEquals(401, response.getBody().getStatus());
        assertEquals("UNAUTHORIZED", response.getBody().getProperties().get("code"));
        assertNotNull(response.getBody().getProperties().get("correlation_id"));
    }

    @Test void mapsMissingConfigurationToFailClosed503() {
        ResponseEntity<ProblemDetail> response = handler.handleOwnerAuthenticationConfiguration(
                new OwnerResolver.ConfigurationException());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertEquals(MediaType.APPLICATION_PROBLEM_JSON, response.getHeaders().getContentType());
        assertNotNull(response.getBody());
        assertEquals(503, response.getBody().getStatus());
        assertEquals("SERVICE_UNAVAILABLE", response.getBody().getProperties().get("code"));
    }

    @Test void mapsUnavailableS1JwksTo503RatherThan401() {
        ResponseEntity<ProblemDetail> response = handler.handleS1JwksUnavailable(
                new edu.softwarelab.starter.integration.s1.S1JwksClient.JwksUnavailableException());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(503, response.getBody().getStatus());
        assertEquals("SERVICE_UNAVAILABLE", response.getBody().getProperties().get("code"));
    }

    @Test void mapsOwnerCustomerBindingMismatchToGenericUnauthorized() {
        ResponseEntity<ProblemDetail> response = handler.handleOwnerIdentityMismatch(
                new edu.softwarelab.starter.integration.s1.S1TransferAccountCheckService.OwnerIdentityMismatchException());
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(401, response.getBody().getStatus());
        assertEquals("UNAUTHORIZED", response.getBody().getProperties().get("code"));
        assertTrue(response.getBody().getDetail().contains("not bound"));
    }
}
