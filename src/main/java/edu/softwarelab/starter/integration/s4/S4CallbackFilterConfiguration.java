package edu.softwarelab.starter.integration.s4;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * Registers the S4 callback authentication filter in the full application.
 * Keeping registration in an application configuration avoids pulling
 * servlet/security infrastructure into controller-only MVC test slices.
 */
@Configuration(proxyBeanMethods = false)
public class S4CallbackFilterConfiguration {

    /**
     * spring-boot-starter-webmvc does not auto-provide a RestClient.Builder.
     * S4RiskAssessmentClient uses this explicit builder so the production
     * ApplicationContext can start without relying on an optional Boot
     * REST-client auto-configuration module.
     */
    @Bean
    public RestClient.Builder s4RestClientBuilder() {
        return RestClient.builder();
    }

    @Bean
    public S4CallbackAuthenticationFilter s4CallbackAuthenticationFilter(
            S4CallbackJwtVerifier verifier,
            ObjectMapper objectMapper) {
        return new S4CallbackAuthenticationFilter(verifier, objectMapper);
    }
}
