package edu.softwarelab.starter.integration.s4;

import java.security.PublicKey;
import java.time.Clock;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.security.CachedRemoteJwksKeyStore;
import edu.softwarelab.starter.security.OwnerSigningKeyProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** S4 callback-specific trust store; it never shares S1's JWKS URI or audience. */
@Component
public class S4CallbackJwksClient implements OwnerSigningKeyProvider {
    private final CachedRemoteJwksKeyStore keyStore;

    @Autowired
    public S4CallbackJwksClient(RestClient.Builder builder,
                                ObjectMapper objectMapper,
                                @Value("${s4.callback.jwks-uri:}") String jwksUri,
                                @Value("${s4.callback.jwks-cache-seconds:300}") long cacheSeconds,
                                @Value("${s4.callback.connect-timeout-ms:500}") int connectTimeoutMs,
                                @Value("${s4.callback.read-timeout-ms:2000}") int readTimeoutMs) {
        this(builder, objectMapper, jwksUri, cacheSeconds, connectTimeoutMs,
                readTimeoutMs, Clock.systemUTC());
    }

    S4CallbackJwksClient(RestClient.Builder builder, ObjectMapper objectMapper,
                         String jwksUri, long cacheSeconds, int connectTimeoutMs,
                         int readTimeoutMs, Clock clock) {
        this.keyStore = new CachedRemoteJwksKeyStore(builder, objectMapper, jwksUri,
                cacheSeconds, connectTimeoutMs, readTimeoutMs, clock);
    }

    @Override
    public PublicKey findSigningKey(String kid) {
        return keyStore.findSigningKey(kid);
    }

    public boolean isConfigured() {
        return keyStore.isConfigured();
    }
}
