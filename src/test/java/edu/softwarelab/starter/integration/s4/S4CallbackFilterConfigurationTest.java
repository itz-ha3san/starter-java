package edu.softwarelab.starter.integration.s4;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.web.client.RestClient;

/**
 * Regression test for the production wiring failure found by the Docker
 * Compose readiness check: S4RiskAssessmentClient requires a RestClient.Builder
 * that spring-boot-starter-webmvc does not auto-register.
 */
class S4CallbackFilterConfigurationTest {

    @Test
    void registersRestClientBuilderAndCallbackFilterBeans() {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext()) {
            ObjectMapper objectMapper = new ObjectMapper();
            context.getBeanFactory().registerSingleton("objectMapper", objectMapper);
            context.getBeanFactory().registerSingleton("s4CallbackJwtVerifier",
                    new S4CallbackJwtVerifier(
                            objectMapper,
                            kid -> null,
                            true,
                            "labbank-s4-rsk",
                            "labbank-s3-pay-callback",
                            "s4-review-service",
                            30,
                            java.time.Clock.systemUTC()));
            context.register(S4CallbackFilterConfiguration.class);
            context.refresh();

            RestClient.Builder first = context.getBean(RestClient.Builder.class);
            assertNotNull(first);
            first.baseUrl("http://s1.example.internal");

            RestClient.Builder second = context.getBean(RestClient.Builder.class);
            assertNotNull(second);
            assertNotSame(first, second,
                    "Provider clients must not share a mutable RestClient.Builder or leak base URLs.");
            assertNotNull(context.getBean(S4CallbackAuthenticationFilter.class));
        }
    }
}
