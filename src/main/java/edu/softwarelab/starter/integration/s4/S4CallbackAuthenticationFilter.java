package edu.softwarelab.starter.integration.s4;

import java.io.IOException;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.config.CorrelationIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/** Protects only the machine-to-machine S4 manual-review callback endpoint. */
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class S4CallbackAuthenticationFilter extends OncePerRequestFilter {

    private static final Pattern CALLBACK_PATH_PATTERN =
            Pattern.compile("^/api/v1/transfers/[^/]+/risk-decision$");

    private final S4CallbackJwtVerifier verifier;
    private final ObjectMapper objectMapper;

    public S4CallbackAuthenticationFilter(S4CallbackJwtVerifier verifier,
                                          ObjectMapper objectMapper) {
        this.verifier = verifier;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path == null || path.isEmpty()) {
            path = request.getRequestURI();
        }
        return !"POST".equalsIgnoreCase(request.getMethod())
                || path == null
                || !CALLBACK_PATH_PATTERN.matcher(path).matches();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain)
            throws ServletException, IOException {
        if (!verifier.isConfigured()) {
            writeProblem(response, request, 503, "SERVICE_UNAVAILABLE",
                    "S4 callback authentication is not configured");
            return;
        }

        String authorization = request.getHeader("Authorization");
        if (authorization == null
                || !authorization.regionMatches(true, 0, "Bearer ", 0, "Bearer ".length())
                || authorization.length() <= "Bearer ".length()) {
            writeProblem(response, request, 401, "UNAUTHORIZED",
                    "A valid S4 service Bearer JWT is required");
            return;
        }

        try {
            // RFC 6750 credentials are exact; never trim trailing whitespace
            // before signature verification.
            verifier.verify(authorization.substring("Bearer ".length()));
        } catch (S4CallbackJwtVerifier.KeySourceUnavailableException ex) {
            // A trust-store outage is an infrastructure failure, not a bad token.
            // S4 retries the callback; no lifecycle or financial state is changed.
            writeProblem(response, request, 503, "SERVICE_UNAVAILABLE",
                    "S4 callback identity keys are temporarily unavailable");
            return;
        } catch (S4CallbackJwtVerifier.ConfigurationException ex) {
            writeProblem(response, request, 503, "SERVICE_UNAVAILABLE",
                    "S4 callback authentication is not configured");
            return;
        } catch (S4CallbackJwtVerifier.VerificationException ex) {
            // Deliberately do not log or echo credentials or token claims.
            writeProblem(response, request, 401, "UNAUTHORIZED",
                    "S4 callback Bearer JWT is invalid or expired");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private void writeProblem(HttpServletResponse response, HttpServletRequest request,
                              int status, String code, String detail) throws IOException {
        String correlationId = request.getHeader(CorrelationIdFilter.HEADER_NAME);
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = "not-provided";
        }
        response.setStatus(status);
        response.setCharacterEncoding("UTF-8");
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), Map.of(
                "type", "https://errors.labbank.example/" + code.toLowerCase(),
                "title", status == 401 ? "Authentication required or failed" : "Dependency unavailable",
                "status", status,
                "code", code,
                "detail", detail,
                "correlation_id", correlationId
        ));
    }
}
