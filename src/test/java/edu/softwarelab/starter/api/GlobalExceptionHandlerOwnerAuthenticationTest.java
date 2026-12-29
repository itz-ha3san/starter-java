package edu.softwarelab.starter.api;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

class GlobalExceptionHandlerOwnerAuthenticationTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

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
