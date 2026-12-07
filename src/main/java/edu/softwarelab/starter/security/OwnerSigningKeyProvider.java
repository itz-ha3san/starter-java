package edu.softwarelab.starter.security;

import java.security.PublicKey;

/** Trusted public-key source for S1-issued Owner JWTs. */
@FunctionalInterface
public interface OwnerSigningKeyProvider {
    /** Returns the trusted RS256 verification key for kid, or null when the kid is unknown. */
    PublicKey findSigningKey(String kid);
}
