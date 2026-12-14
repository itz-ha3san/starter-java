package edu.softwarelab.starter.domain;

/** One immutable S2 transport is selected for the complete lifecycle of a transfer. */
public enum S2Transport {
    KAFKA,
    REST;

    public static S2Transport parse(String value) {
        if (value == null || value.isBlank()) return KAFKA;
        try {
            return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("S2_TRANSPORT must be KAFKA or REST", ex);
        }
    }
}
