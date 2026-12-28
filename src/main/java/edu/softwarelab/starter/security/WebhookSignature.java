package edu.softwarelab.starter.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** HMAC-SHA256 signing and verification for the S5 -> S3 settlement webhook. */
public final class WebhookSignature {
    public static final Duration TOLERANCE = Duration.ofMinutes(5);
    private static final Pattern HEADER =
            Pattern.compile("t=([0-9]{1,12}),v1=([0-9a-f]{64})");

    public enum Result { OK, MALFORMED, EXPIRED, BAD_SIGNATURE }

    private static String compute(byte[] secret, long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (Exception ex) {
            throw new IllegalStateException("Could not calculate webhook HMAC", ex);
        }
    }

    public static String sign(byte[] secret, byte[] rawBody, Instant now) {
        long timestamp = now.getEpochSecond();
        return "t=" + timestamp + ",v1=" + compute(secret, timestamp, rawBody);
    }

    /** Accepts the current and, during rotation only, the previous secret. */
    public static Result verify(String header, byte[] rawBody, Instant now, byte[]... secrets) {
        if (header == null || rawBody == null || now == null || secrets == null)
            return Result.MALFORMED;

        Matcher matcher = HEADER.matcher(header);
        if (!matcher.matches())
            return Result.MALFORMED;

        final long timestamp;
        try {
            timestamp = Long.parseLong(matcher.group(1));
        } catch (NumberFormatException ex) {
            return Result.MALFORMED;
        }

        try {
            if (Duration.between(Instant.ofEpochSecond(timestamp), now).abs().compareTo(TOLERANCE) > 0)
                return Result.EXPIRED;
        } catch (RuntimeException ex) {
            return Result.MALFORMED;
        }

        byte[] supplied = matcher.group(2).getBytes(StandardCharsets.US_ASCII);
        boolean matched = false;
        for (byte[] secret : secrets) {
            if (secret == null || secret.length == 0)
                continue;
            byte[] expected = compute(secret, timestamp, rawBody).getBytes(StandardCharsets.US_ASCII);
            // Evaluate every configured key; never short-circuit key rotation checks.
            matched |= MessageDigest.isEqual(expected, supplied);
        }
        return matched ? Result.OK : Result.BAD_SIGNATURE;
    }

    private WebhookSignature() { }
}
