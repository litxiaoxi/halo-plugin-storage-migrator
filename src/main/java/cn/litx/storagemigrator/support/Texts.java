package cn.litx.storagemigrator.support;

/**
 * Small string helpers.
 */
public final class Texts {

    private Texts() {
    }

    public static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public static boolean isNotBlank(String value) {
        return !isBlank(value);
    }

    public static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        var trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static String defaultIfBlank(String value, String fallback) {
        return isBlank(value) ? fallback : value;
    }

    public static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (var value : values) {
            if (isNotBlank(value)) {
                return value;
            }
        }
        return null;
    }

    /** Truncates a string to at most {@code max} characters (never null). */
    public static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        if (max <= 0 || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    /** Truncates a string to at most {@code max} characters, or returns null. */
    public static String truncateToNull(String value, int max) {
        if (value == null) {
            return null;
        }
        return truncate(value, max);
    }
}
