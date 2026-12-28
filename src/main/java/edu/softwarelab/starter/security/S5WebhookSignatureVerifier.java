package edu.softwarelab.starter.security;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Loads S5 -> S3 webhook secrets and fails closed when the current key is absent. */
@Component
public final class S5WebhookSignatureVerifier {
    private static final Logger log = LoggerFactory.getLogger(S5WebhookSignatureVerifier.class);

    private final byte[] currentSecret;
    private final byte[] previousSecret;

    public S5WebhookSignatureVerifier(
            @Value("${s5.webhook.current-secret:}") String currentSecret,
            @Value("${s5.webhook.previous-secret:}") String previousSecret) {
        this.currentSecret = encode(currentSecret);
        this.previousSecret = encode(previousSecret);
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (currentSecret == null)
            throw new WebhookSignatureConfigurationException();

        WebhookSignature.Result result = WebhookSignature.verify(
                signatureHeader, rawBody, Instant.now(), currentSecret, previousSecret);
        if (result != WebhookSignature.Result.OK) {
            // Keep the reason in service logs only; never disclose it to the sender.
            log.warn("Rejected S5 settlement webhook signature reason={}", result);
            throw new UnauthorizedWebhookSignatureException();
        }
    }

    private static byte[] encode(String secret) {
        return secret == null || secret.isBlank() ? null : secret.getBytes(StandardCharsets.UTF_8);
    }

    public static final class UnauthorizedWebhookSignatureException extends RuntimeException {
        public UnauthorizedWebhookSignatureException() {
            super("Webhook authentication failed");
        }
    }

    public static final class WebhookSignatureConfigurationException extends RuntimeException {
        public WebhookSignatureConfigurationException() {
            super("S5_TO_S3_WEBHOOK_SECRET is not configured");
        }
    }
}
