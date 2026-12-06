package edu.softwarelab.starter.security;

import java.io.Serial;
import java.util.Optional;
import java.util.UUID;

/** Resolves the authenticated owner from the S3 owner Bearer token. */
public interface OwnerResolver {
    /** Empty means owner authentication is disabled. */
    Optional<UUID> resolveOwnerId(String authorizationHeader);

    boolean isEnabled();

    /** Safe authentication failure; it never contains the submitted token. */
    final class AuthenticationException extends RuntimeException {
        @Serial private static final long serialVersionUID = 1L;
        public AuthenticationException() { super("Owner authentication failed"); }
    }

    /** Distinguishes server misconfiguration from invalid caller credentials. */
    final class ConfigurationException extends RuntimeException {
        @Serial private static final long serialVersionUID = 1L;
        public ConfigurationException() { super("Owner authentication is not configured"); }
    }
}
