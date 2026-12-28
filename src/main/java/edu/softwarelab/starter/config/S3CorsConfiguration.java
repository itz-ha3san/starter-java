package edu.softwarelab.starter.config;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Same-origin is the default deployment model: the frontend Nginx proxies /api
 * to this service, so browsers do not need cross-origin access by default.
 * Operators may opt in to exact trusted browser origins with S3_CORS_ALLOWED_ORIGINS.
 */
@Configuration
public class S3CorsConfiguration implements WebMvcConfigurer {

    private final List<String> allowedOrigins;

    public S3CorsConfiguration(
            @Value("${s3.web.cors.allowed-origins:}") String configuredOrigins) {
        this.allowedOrigins = parseAllowedOrigins(configuredOrigins);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOrigins(allowedOrigins.toArray(String[]::new))
                .allowedMethods("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")
                .allowedHeaders("Accept", "Authorization", "Content-Type",
                        "Idempotency-Key", "X-Correlation-ID")
                .exposedHeaders("X-Correlation-ID", "Retry-After")
                .allowCredentials(false)
                .maxAge(3600);
    }

    private static List<String> parseAllowedOrigins(String configuredOrigins) {
        if (configuredOrigins == null || configuredOrigins.isBlank()) {
            return List.of();
        }

        return Arrays.stream(configuredOrigins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .map(S3CorsConfiguration::validateAndNormalizeOrigin)
                .distinct()
                .toList();
    }

    private static String validateAndNormalizeOrigin(String origin) {
        if (origin.contains("*")) {
            throw new IllegalArgumentException(
                    "CORS origins must be explicit origins; wildcard origins are not allowed");
        }

        URI uri;
        try {
            uri = URI.create(origin);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid S3 CORS origin: " + origin, ex);
        }

        String scheme = uri.getScheme();
        boolean httpScheme = "http".equalsIgnoreCase(scheme)
                || "https".equalsIgnoreCase(scheme);
        String path = uri.getRawPath();
        if (!httpScheme
                || uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || (path != null && !path.isEmpty() && !"/".equals(path))) {
            throw new IllegalArgumentException(
                    "CORS entries must be exact http(s) origins without paths or credentials: " + origin);
        }

        return origin.endsWith("/") ? origin.substring(0, origin.length() - 1) : origin;
    }
}
