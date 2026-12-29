package cn.litx.storagemigrator.support;

import java.security.SecureRandom;

/**
 * Short DNS-label-safe identifier generator used for job, item and rewrite
 * item names.
 */
public final class Ids {

    private static final String ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz";
    private static final int SHORT_ID_LENGTH = 12;
    private static final int TRACE_ID_LENGTH = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    private Ids() {
    }

    /** Generates a random lowercase alphanumeric identifier. */
    public static String shortId() {
        return randomString(SHORT_ID_LENGTH);
    }

    /** Generates a prefixed identifier such as {@code job-xxxxxxxxxxxx}. */
    public static String named(String prefix) {
        if (Texts.isBlank(prefix)) {
            return shortId();
        }
        return prefix + "-" + shortId();
    }

    /** Generates a trace id for unexpected server errors. */
    public static String traceId() {
        return randomString(TRACE_ID_LENGTH);
    }

    private static String randomString(int length) {
        var builder = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            builder.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return builder.toString();
    }
}
