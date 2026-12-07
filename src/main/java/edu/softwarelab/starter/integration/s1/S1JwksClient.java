package edu.softwarelab.starter.integration.s1;

import java.io.IOException;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URI;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.security.OwnerSigningKeyProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Retrieves and caches S1's pinned JWKS endpoint. Only explicitly published
 * RSA signing keys with alg=RS256 and use=sig are trusted.
 */
@Component
public class S1JwksClient implements OwnerSigningKeyProvider {
    private static final int MIN_RSA_BITS = 2048;
    private static final int MAX_RSA_BITS = 4096;
    private static final int MAX_JWKS_DOCUMENT_CHARS = 256 * 1024;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final URI jwksUri;
    private final long cacheSeconds;
    private final Clock clock;
    private final Object refreshLock = new Object();
    private volatile CachedJwks cached;
    private Instant lastUnknownKidRefresh = Instant.MIN;

    @Autowired
    public S1JwksClient(RestClient.Builder builder,
                        ObjectMapper objectMapper,
                        @Value("${s1.owner-jwt.jwks-uri:}") String jwksUri,
                        @Value("${s1.owner-jwt.jwks-cache-seconds:300}") long cacheSeconds,
                        @Value("${s1.owner-jwt.connect-timeout-ms:500}") int connectTimeoutMs,
                        @Value("${s1.owner-jwt.read-timeout-ms:2000}") int readTimeoutMs) {
        this(builder, objectMapper, jwksUri, cacheSeconds, connectTimeoutMs, readTimeoutMs,
                Clock.systemUTC());
    }

    S1JwksClient(RestClient.Builder builder, ObjectMapper objectMapper,
                 String jwksUri, long cacheSeconds, int connectTimeoutMs,
                 int readTimeoutMs, Clock clock) {
        if (cacheSeconds < 1 || cacheSeconds > 3600
                || connectTimeoutMs < 1 || readTimeoutMs < 1) {
            throw new IllegalArgumentException("Invalid S1 JWKS cache or timeout configuration");
        }
        try {
            this.jwksUri = jwksUri == null || jwksUri.isBlank() ? null : URI.create(jwksUri);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("S1 JWKS URI is invalid", ex);
        }
        this.cacheSeconds = cacheSeconds;
        this.clock = clock;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String httpMethod)
                    throws IOException {
                super.prepareConnection(connection, httpMethod);
                // The JWKS URL is pinned by deployment configuration. Never
                // follow a provider-controlled redirect to another host.
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.restClient = builder.requestFactory(factory).build();
    }

    @Override
    public PublicKey findSigningKey(String kid) {
        if (kid == null || kid.isBlank()) return null;

        CachedJwks beforeLookup = cached;
        boolean cacheWasFresh = isFresh(beforeLookup);
        Map<String, PublicKey> keys = load(false);
        PublicKey key = keys.get(kid);
        if (key != null) return key;

        // If load(false) just fetched a stale/empty cache, that network read
        // already checked the current key set. Otherwise force one refresh for
        // a potential S1 key rotation. Throttle unknown-kid refreshes globally
        // to prevent attacker-controlled random kids from hammering S1.
        if (!cacheWasFresh) return null;
        synchronized (refreshLock) {
            Instant now = Instant.now(clock);
            if (now.isBefore(lastUnknownKidRefresh.plusSeconds(5))) {
                CachedJwks current = cached;
                return current == null ? null : current.keys().get(kid);
            }
            lastUnknownKidRefresh = now;
            return load(true).get(kid);
        }
    }

    private Map<String, PublicKey> load(boolean forceRefresh) {
        CachedJwks snapshot = cached;
        if (!forceRefresh && isFresh(snapshot)) return snapshot.keys();

        synchronized (refreshLock) {
            snapshot = cached;
            if (!forceRefresh && isFresh(snapshot)) return snapshot.keys();

            boolean https = jwksUri != null && "https".equalsIgnoreCase(jwksUri.getScheme());
            boolean localHttp = jwksUri != null
                    && "http".equalsIgnoreCase(jwksUri.getScheme())
                    && ("localhost".equalsIgnoreCase(jwksUri.getHost())
                        || "127.0.0.1".equals(jwksUri.getHost())
                        || "host.docker.internal".equalsIgnoreCase(jwksUri.getHost()));
            if (jwksUri == null || jwksUri.getHost() == null
                    || jwksUri.getUserInfo() != null || jwksUri.getFragment() != null
                    || jwksUri.getQuery() != null || (!https && !localHttp)) {
                throw new JwksConfigurationException();
            }
            try {
                byte[] payload = restClient.get().uri(jwksUri).retrieve().body(byte[].class);
                if (payload == null || payload.length == 0
                        || payload.length > MAX_JWKS_DOCUMENT_CHARS) {
                    throw new JwksUnavailableException();
                }
                JsonNode document = objectMapper.readTree(payload);
                if (document == null || !document.isObject()
                        || !document.path("keys").isArray()) {
                    throw new JwksUnavailableException();
                }
                Map<String, PublicKey> keys = parseKeys(document.path("keys"));
                if (keys.isEmpty()) throw new JwksUnavailableException();
                CachedJwks fresh = new CachedJwks(Map.copyOf(keys), Instant.now(clock));
                cached = fresh;
                return fresh.keys();
            } catch (JwksConfigurationException | JwksUnavailableException ex) {
                throw ex;
            } catch (RestClientException ex) {
                throw new JwksUnavailableException(ex);
            } catch (Exception ex) {
                throw new JwksUnavailableException(ex);
            }
        }
    }

    private boolean isFresh(CachedJwks value) {
        return value != null
                && Instant.now(clock).isBefore(value.fetchedAt().plusSeconds(cacheSeconds));
    }

    private Map<String, PublicKey> parseKeys(JsonNode jwkArray) throws Exception {
        Map<String, PublicKey> keys = new HashMap<>();
        for (JsonNode jwk : jwkArray) {
            if (!jwk.isObject()) throw new JwksUnavailableException();
            if (!"RSA".equals(jwk.path("kty").asText())
                    || !"sig".equals(jwk.path("use").asText())
                    || !"RS256".equals(jwk.path("alg").asText())) {
                continue;
            }
            if (jwk.has("key_ops")) {
                JsonNode keyOps = jwk.path("key_ops");
                if (!keyOps.isArray() || keyOps.size() != 1
                        || !"verify".equals(keyOps.get(0).asText())) {
                    continue;
                }
            }

            String kid = jwk.path("kid").asText();
            String modulus = jwk.path("n").asText();
            String exponent = jwk.path("e").asText();
            if (kid.isBlank() || modulus.isBlank() || exponent.isBlank()
                    || kid.length() > 128 || modulus.length() > 4096 || exponent.length() > 32) {
                throw new JwksUnavailableException();
            }

            byte[] nBytes = Base64.getUrlDecoder().decode(modulus);
            byte[] eBytes = Base64.getUrlDecoder().decode(exponent);
            BigInteger n = new BigInteger(1, nBytes);
            BigInteger e = new BigInteger(1, eBytes);
            if (n.bitLength() < MIN_RSA_BITS || n.bitLength() > MAX_RSA_BITS
                    || e.compareTo(BigInteger.valueOf(3)) < 0
                    || e.bitLength() > 32 || !e.testBit(0)) {
                throw new JwksUnavailableException();
            }

            PublicKey publicKey = KeyFactory.getInstance("RSA")
                    .generatePublic(new RSAPublicKeySpec(n, e));
            if (!(publicKey instanceof RSAPublicKey rsa)
                    || rsa.getModulus().bitLength() < MIN_RSA_BITS) {
                throw new JwksUnavailableException();
            }
            if (keys.putIfAbsent(kid, publicKey) != null) {
                throw new JwksUnavailableException();
            }
        }
        return keys;
    }

    private record CachedJwks(Map<String, PublicKey> keys, Instant fetchedAt) { }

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
