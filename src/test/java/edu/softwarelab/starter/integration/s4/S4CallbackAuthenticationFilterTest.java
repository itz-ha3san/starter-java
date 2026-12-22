package edu.softwarelab.starter.integration.s4;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.security.CachedRemoteJwksKeyStore;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class S4CallbackAuthenticationFilterTest {
    private static final String CALLBACK_PATH =
            "/api/v1/transfers/0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b/risk-decision";

    @Test
    void returns503WhenTheDedicatedCallbackJwksIsNotConfigured() throws Exception {
        S4CallbackJwtVerifier verifier = new S4CallbackJwtVerifier(
                new ObjectMapper(), kid -> null, false,
                "labbank-s4-rsk", "labbank-s3-pay-callback",
                "s4-review-service", 30, java.time.Clock.systemUTC());
        S4CallbackAuthenticationFilter filter =
                new S4CallbackAuthenticationFilter(verifier, new ObjectMapper());

        MockHttpServletResponse response = invoke(filter, null, new MockHttpServletRequest());

        assertEquals(503, response.getStatus());
        assertTrue(response.getContentType() != null && response.getContentType().startsWith("application/problem+json"));
        assertTrue(response.getContentAsString().contains("SERVICE_UNAVAILABLE"));
    }

    @Test
    void returns503WhenTrustedCallbackKeysAreTemporarilyUnavailable() throws Exception {
        S4CallbackJwtVerifier verifier = new S4CallbackJwtVerifier(
                new ObjectMapper(), kid -> {
                    throw new CachedRemoteJwksKeyStore.JwksUnavailableException();
                }, true, "labbank-s4-rsk", "labbank-s3-pay-callback",
                "s4-review-service", 30, java.time.Clock.systemUTC());
        S4CallbackAuthenticationFilter filter =
                new S4CallbackAuthenticationFilter(verifier, new ObjectMapper());

        MockHttpServletResponse response = invoke(filter, "Bearer " + wellFormedUnknownKeyJwt(), new MockHttpServletRequest());

        assertEquals(503, response.getStatus());
        assertTrue(response.getContentType() != null && response.getContentType().startsWith("application/problem+json"));
        assertTrue(response.getContentAsString().contains("SERVICE_UNAVAILABLE"));
    }

    @Test
    void returns401ForMalformedOrUntrustedCallbackToken() throws Exception {
        S4CallbackJwtVerifier verifier = new S4CallbackJwtVerifier(
                new ObjectMapper(), kid -> null, true,
                "labbank-s4-rsk", "labbank-s3-pay-callback",
                "s4-review-service", 30, java.time.Clock.systemUTC());
        S4CallbackAuthenticationFilter filter =
                new S4CallbackAuthenticationFilter(verifier, new ObjectMapper());

        MockHttpServletResponse response = invoke(filter, "Bearer a.b.c", new MockHttpServletRequest());

        assertEquals(401, response.getStatus());
        assertTrue(response.getContentType() != null && response.getContentType().startsWith("application/problem+json"));
        assertTrue(response.getContentAsString().contains("UNAUTHORIZED"));
    }

    @Test
    void doesNotInvokeTheCallbackControllerForRejectedAuthentication() throws Exception {
        S4CallbackJwtVerifier verifier = new S4CallbackJwtVerifier(
                new ObjectMapper(), kid -> null, true,
                "labbank-s4-rsk", "labbank-s3-pay-callback",
                "s4-review-service", 30, java.time.Clock.systemUTC());
        S4CallbackAuthenticationFilter filter =
                new S4CallbackAuthenticationFilter(verifier, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", CALLBACK_PATH);
        request.addHeader("Authorization", "Bearer a.b.c");
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean[] continued = {false};

        filter.doFilter(request, response, (servletRequest, servletResponse) -> continued[0] = true);

        assertFalse(continued[0]);
        assertEquals(401, response.getStatus());
    }

    @Test
    void doesNotInterceptPathsOutsideTheExactCallbackRoute() throws Exception {
        S4CallbackJwtVerifier verifier = new S4CallbackJwtVerifier(
                new ObjectMapper(), kid -> null, true,
                "labbank-s4-rsk", "labbank-s3-pay-callback",
                "s4-review-service", 30, java.time.Clock.systemUTC());
        S4CallbackAuthenticationFilter filter =
                new S4CallbackAuthenticationFilter(verifier, new ObjectMapper());

        for (String path : new String[] {
                "/api/v1/transfers//risk-decision",
                "/api/v1/transfers/0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b/nested/risk-decision",
                "/api/v1/customer/transfers/0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b/risk-decision"
        }) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
            MockHttpServletResponse response = new MockHttpServletResponse();
            boolean[] continued = {false};
            filter.doFilter(request, response, (servletRequest, servletResponse) -> continued[0] = true);
            assertTrue(continued[0], "unexpected interception of " + path);
            assertEquals(200, response.getStatus());
        }
    }

    private static String wellFormedUnknownKeyJwt() {
        String header = encode("""
                {"alg":"RS256","typ":"JWT","kid":"s4-callback-test"}
                """.trim());
        String claims = encode("""
                {"iss":"labbank-s4-rsk","aud":"labbank-s3-pay-callback",
                 "sub":"s4-review-service","token_use":"s4_review_callback",
                 "iat":%d,"exp":%d,"jti":"0192f5a0-6666-7aaa-8bbb-0123456789ab"}
                """.formatted(Instant.now().getEpochSecond(),
                        Instant.now().plusSeconds(120).getEpochSecond()));
        // The key provider throws before signature verification is attempted.
        return header + "." + claims + ".AA";
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static MockHttpServletResponse invoke(S4CallbackAuthenticationFilter filter,
                                                  String authorization,
                                                  MockHttpServletRequest request) throws Exception {
        request.setMethod("POST");
        request.setRequestURI(CALLBACK_PATH);
        if (authorization != null) request.addHeader("Authorization", authorization);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (servletRequest, servletResponse) -> fail("Rejected callback reached controller");
        filter.doFilter(request, response, chain);
        return response;
    }
}
