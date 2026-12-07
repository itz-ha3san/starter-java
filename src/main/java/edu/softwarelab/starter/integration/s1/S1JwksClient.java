package edu.softwarelab.starter.integration.s1;

import java.security.PublicKey;
import java.time.Clock;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.security.CachedRemoteJwksKeyStore;
import edu.softwarelab.starter.security.OwnerSigningKeyProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** S1-specific configuration wrapper around the shared hardened JWKS key store. */
@Component
public class S1JwksClient implements OwnerSigningKeyProvider {
    private final CachedRemoteJwksKeyStore keyStore;

    @Autowired
    public S1JwksClient(RestClient.Builder builder,
                        ObjectMapper objectMapper,
                        @Value("${s1.owner-jwt.jwks-uri:}") String jwksUri,
                        @Value("${s1.owner-jwt.jwks-cache-seconds:300}") long cacheSeconds,
                        @Value("${s1.owner-jwt.connect-timeout-ms:500}") int connectTimeoutMs,
                        @Value("${s1.owner-jwt.read-timeout-ms:2000}") int readTimeoutMs) {
        this(builder, objectMapper, jwksUri, cacheSeconds, connectTimeoutMs,
                readTimeoutMs, Clock.systemUTC());
    }

    S1JwksClient(RestClient.Builder builder, ObjectMapper objectMapper,
                 String jwksUri, long cacheSeconds, int connectTimeoutMs,
                 int readTimeoutMs, Clock clock) {
        this.keyStore = new CachedRemoteJwksKeyStore(builder, objectMapper, jwksUri,
                cacheSeconds, connectTimeoutMs, readTimeoutMs, clock);
    }

    @Override
    public PublicKey findSigningKey(String kid) {
        try {
            return keyStore.findSigningKey(kid);
        } catch (CachedRemoteJwksKeyStore.JwksUnavailableException ex) {
            throw new JwksUnavailableException(ex);
        } catch (CachedRemoteJwksKeyStore.JwksConfigurationException ex) {
            throw new JwksConfigurationException();
        }
    }

    public boolean isConfigured() {
        return keyStore.isConfigured();
    }

    public static class JwksUnavailableException extends RuntimeException {
        public JwksUnavailableException() {
            super("S1 signing keys are temporarily unavailable");
        }
        public JwksUnavailableException(Throwable cause) {
            super("S1 signing keys are temporarily unavailable", cause);
        }
    }

    public static class JwksConfigurationException extends RuntimeException {
        public JwksConfigurationException() {
            super("S1 JWKS URI is not configured");
        }
    }
}
