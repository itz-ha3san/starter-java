package edu.softwarelab.starter.config;

import edu.softwarelab.starter.domain.S2Transport;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Prevents selecting the financial REST transport with no provider credential.
 *
 * <p>The adapter clients independently enforce HTTPS whenever a service token is
 * configured. This guard makes missing credentials a startup error instead of
 * allowing the Saga to remain indefinitely retrying an authentication failure.
 */
@Component
public class S2RestTransportConfigurationValidator {

    public S2RestTransportConfigurationValidator(
            @Value("${s2.transport:KAFKA}") String configuredTransport,
            @Value("${s2.rest.service-token:}") String serviceToken,
            @Value("${s2.transfer-reconciliation.enabled:false}") boolean reconciliationEnabled) {
        validate(configuredTransport, serviceToken, reconciliationEnabled);
    }

    static void validate(String configuredTransport, String serviceToken) {
        validate(configuredTransport, serviceToken, false);
    }

    static void validate(String configuredTransport, String serviceToken, boolean reconciliationEnabled) {
        if (S2Transport.parse(configuredTransport) != S2Transport.REST && !reconciliationEnabled) {
            return;
        }
        if (serviceToken == null || serviceToken.isBlank()) {
            throw new IllegalStateException(
                    "S2 REST operations or transfer reconciliation require S2_REST_SERVICE_TOKEN; refusing to start without provider authentication");
        }
        if (!serviceToken.equals(serviceToken.trim())) {
            throw new IllegalStateException(
                    "S2_REST_SERVICE_TOKEN must not contain leading or trailing whitespace");
        }
    }
}
