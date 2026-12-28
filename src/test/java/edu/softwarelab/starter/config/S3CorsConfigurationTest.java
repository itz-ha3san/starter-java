package edu.softwarelab.starter.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;

class S3CorsConfigurationTest {

    @Test
    void deniesEveryCrossOriginRequestWhenNoOriginsAreConfigured() {
        CorsConfiguration cors = corsFor("");

        assertThat(cors.checkOrigin("https://untrusted.example")).isNull();
        assertThat(cors.checkOrigin("http://localhost:3000")).isNull();
        assertThat(cors.getAllowCredentials()).isFalse();
    }

    @Test
    void allowsOnlyExplicitOriginsAndNeverCredentials() {
        CorsConfiguration cors = corsFor("https://portal.example, http://localhost:3000/");

        assertThat(cors.checkOrigin("https://portal.example")).isEqualTo("https://portal.example");
        assertThat(cors.checkOrigin("http://localhost:3000")).isEqualTo("http://localhost:3000");
        assertThat(cors.checkOrigin("https://attacker.example")).isNull();
        assertThat(cors.getAllowCredentials()).isFalse();
        assertThat(cors.getAllowedMethods())
                .containsExactly("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");
        assertThat(cors.getAllowedHeaders())
                .contains("Authorization", "Content-Type", "Idempotency-Key", "X-Correlation-ID");
    }

    @Test
    void rejectsWildcardOrigins() {
        assertThatThrownBy(() -> new S3CorsConfiguration("*"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("wildcard");
    }

    @Test
    void rejectsOriginsContainingPathsOrCredentials() {
        assertThatThrownBy(() -> new S3CorsConfiguration("https://portal.example/app"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact http(s) origins");
        assertThatThrownBy(() -> new S3CorsConfiguration("https://user:pass@portal.example"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact http(s) origins");
    }

    private static CorsConfiguration corsFor(String origins) {
        TestCorsRegistry registry = new TestCorsRegistry();
        new S3CorsConfiguration(origins).addCorsMappings(registry);
        return registry.configurations().get("/api/**");
    }

    private static final class TestCorsRegistry extends CorsRegistry {
        Map<String, CorsConfiguration> configurations() {
            return super.getCorsConfigurations();
        }
    }
}
