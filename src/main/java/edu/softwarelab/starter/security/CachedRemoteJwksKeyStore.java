package edu.softwarelab.starter.security;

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
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Shared, fail-closed loader for a deployment-pinned JWKS endpoint.
 * Only RSA-2048..4096 signing keys explicitly marked for RS256 verification
 * are exposed. A token can never influence the URL used to retrieve keys.
 */
public final class CachedRemoteJwksKeyStore implements OwnerSigningKeyProvider {
    private static final int MIN_RSA_BITS = 2048;
    private static final int MAX_RSA_BITS = 4096;
    private static final int MAX_JWKS_DOCUMENT_BYTES = 256 * 1024;
    private static final long UNKNOWN_KID_REFRESH_INTERVAL_SECONDS = 5;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final URI jwksUri;
    private final long cacheSeconds;
    private final Clock clock;
    private final Object refreshLock = new Object();
    private volatile CachedJwks cached;
    private Instant lastUnknownKidRefresh = Instant.MIN;

    public CachedRemoteJwksKeyStore(RestClient.Builder builder,
                                   ObjectMapper objectMapper,
                                   String jwksUri,
                                   long cacheSeconds,
                                   int connectTimeoutMs,
                                   int readTimeoutMs) {
        this(builder, objectMapper, jwksUri, cacheSeconds,
                connectTimeoutMs, readTimeoutMs, Clock.systemUTC());
    }

    public CachedRemoteJwksKeyStore(RestClient.Builder builder,
                                   ObjectMapper objectMapper,
                                   String jwksUri,
                                   long cacheSeconds,
                                   int connectTimeoutMs,
                                   int readTimeoutMs,
                                   Clock clock) {
        if (cacheSeconds < 1 || cacheSeconds > 3600
                || connectTimeoutMs < 1 || readTimeoutMs < 1) {
            throw new IllegalArgumentException("Invalid JWKS cache or HTTP timeout configuration");
        }
        try {
            this.jwksUri = jwksUri == null || jwksUri.isBlank() ? null : URI.create(jwksUri);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("JWKS URI is invalid", ex);
        }
        this.cacheSeconds = cacheSeconds;
        this.clock = clock;
        this.objectMapper = objectMapper;

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String httpMethod)
                    throws IOException {
                super.prepareConnection(connection, httpMethod);
                // The JWKS URI is deployment-pinned. A 3xx must never cause a
                // request to a second host or to a token-controlled location.
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.restClient = builder.requestFactory(factory).build();
    }

    @Override
    public PublicKey findSigningKey(String kid) {
        if (kid == null || kid.isBlank() || kid.length() > 128) return null;

        CachedJwks beforeLookup = cached;
        boolean cacheWasFresh = isFresh(beforeLookup);
        Map<String, PublicKey> keys = load(false);
        PublicKey key = keys.get(kid);
        if (key != null) return key;

        // A stale/empty cache has just been fetched. Do not fetch it twice.
        // On a fresh cache, allow one immediate rotation refresh, globally
        // throttled so attacker-controlled random kids cannot hammer an issuer.
        if (!cacheWasFresh) return null;
        synchronized (refreshLock) {
            Instant now = Instant.now(clock);
            if (now.isBefore(lastUnknownKidRefresh.plusSeconds(UNKNOWN_KID_REFRESH_INTERVAL_SECONDS))) {
                CachedJwks current = cached;
                return current == null ? null : current.keys().get(kid);
            }
            lastUnknownKidRefresh = now;
            return load(true).get(kid);
        }
    }

    public boolean isConfigured() {
        return isPermittedUri(jwksUri);
    }

    private Map<String, PublicKey> load(boolean forceRefresh) {
        CachedJwks snapshot = cached;
        if (!forceRefresh && isFresh(snapshot)) return snapshot.keys();

        synchronized (refreshLock) {
            snapshot = cached;
            if (!forceRefresh && isFresh(snapshot)) return snapshot.keys();
            if (!isPermittedUri(jwksUri)) throw new JwksConfigurationException();

            try {
                byte[] payload = restClient.get().uri(jwksUri).retrieve().body(byte[].class);
                if (payload == null || payload.length == 0
                        || payload.length > MAX_JWKS_DOCUMENT_BYTES) {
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

    private static boolean isPermittedUri(URI uri) {
        if (uri == null || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getFragment() != null || uri.getQuery() != null) {
            return false;
        }
        String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        boolean localDevelopmentHost = "localhost".equals(host)
                || host.endsWith(".localhost")
                || "127.0.0.1".equals(host)
                || "::1".equals(host)
                || "host.docker.internal".equals(host);
        if ("https".equalsIgnoreCase(uri.getScheme())) {
            // A locally hosted HTTPS JWKS endpoint with an untrusted/self-signed
            // certificate is a development configuration, not a production trust
            // anchor. Only deployment-pinned non-loopback HTTPS origins are allowed.
            return !localDevelopmentHost;
        }
        return "http".equalsIgnoreCase(uri.getScheme()) && localDevelopmentHost;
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

            BigInteger n = new BigInteger(1, Base64.getUrlDecoder().decode(modulus));
            BigInteger e = new BigInteger(1, Base64.getUrlDecoder().decode(exponent));
            if (n.bitLength() < MIN_RSA_BITS || n.bitLength() > MAX_RSA_BITS
                    || e.compareTo(BigInteger.valueOf(3)) < 0
                    || e.bitLength() > 32 || !e.testBit(0)) {
                throw new JwksUnavailableException();
            }

            PublicKey publicKey = KeyFactory.getInstance("RSA")
                    .generatePublic(new RSAPublicKeySpec(n, e));
            if (!(publicKey instanceof RSAPublicKey rsa)
                    || rsa.getModulus().bitLength() < MIN_RSA_BITS
                    || rsa.getModulus().bitLength() > MAX_RSA_BITS) {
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
            super("Trusted signing keys are temporarily unavailable");
        }
        public JwksUnavailableException(Throwable cause) {
            super("Trusted signing keys are temporarily unavailable", cause);
        }
    }

    public static class JwksConfigurationException extends RuntimeException {
        public JwksConfigurationException() {
            super("JWKS URI is not configured or is not permitted");
        }
    }
}
