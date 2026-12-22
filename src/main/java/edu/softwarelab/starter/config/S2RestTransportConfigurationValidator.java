package edu.softwarelab.starter.config;

import edu.softwarelab.starter.domain.S2Transport;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Validates only the local S2 transport selection syntax and token formatting.
 * Missing S2 REST configuration is handled when an S2 operation is attempted;
 * it must not prevent the independent S3 process from starting.
 */
@Component
public class S2RestTransportConfigurationValidator {

    public S2RestTransportConfigurationValidator(
            @Value("${s2.transport:KAFKA}") String configuredTransport,
            @Value("${s2.rest.service-token:}") String serviceToken) {
        validate(configuredTransport, serviceToken);
    }

    static void validate(String configuredTransport, String serviceToken) {
        S2Transport.parse(configuredTransport);
        if (serviceToken != null && !serviceToken.isBlank()
                && !serviceToken.equals(serviceToken.trim())) {
            throw new IllegalStateException(
                    "S2_REST_SERVICE_TOKEN must not contain leading or trailing whitespace");
        }
    }
}
