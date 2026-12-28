package edu.softwarelab.starter.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestBodySizeLimitFilterTest {
    private final RequestBodySizeLimitFilter filter =
            new RequestBodySizeLimitFilter(32, new ObjectMapper());

    @Test
    void oversizedBodyReturns413ProblemAndNeverInvokesDownstreamChain() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/transfers") {
            @Override
            public long getContentLengthLong() {
                return -1L; // Simulate chunked transfer with no declared Content-Length.
            }
        };
        request.setContentType("application/json");
        request.setContent("{\"amount\":123456789012345678901234567890}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean downstreamInvoked = new AtomicBoolean(false);
        FilterChain downstream = (req, res) -> downstreamInvoked.set(true);

        filter.doFilter(request, response, downstream);

        assertEquals(413, response.getStatus());
        assertTrue(response.getContentType().startsWith("application/problem+json"));
        assertTrue(response.getContentAsString().contains("\"code\":\"PAYLOAD_TOO_LARGE\""));
        assertFalse(downstreamInvoked.get(), "oversized requests must not reach controllers or services");
    }

    @Test
    void bodyAtOrBelowLimitIsReplayedUnchangedToDownstreamChain() throws Exception {
        byte[] body = "{\"amount\":10}".getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/transfers");
        request.setContentType("application/json");
        request.setContent(body);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean downstreamInvoked = new AtomicBoolean(false);

        filter.doFilter(request, response, (wrapped, res) -> {
            downstreamInvoked.set(true);
            assertEquals("{\"amount\":10}", new String(wrapped.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8));
        });

        assertTrue(downstreamInvoked.get());
        assertEquals(200, response.getStatus());
    }
}
