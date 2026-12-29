package cn.litx.storagemigrator.support;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/**
 * Time helpers. API timestamps use RFC 3339 UTC strings.
 */
public final class Times {

    private static final DateTimeFormatter RFC3339 = DateTimeFormatter.ISO_INSTANT;

    private Times() {
    }

    /** Current instant truncated to milliseconds so it round-trips cleanly. */
    public static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    /** Formats an instant as RFC 3339 UTC (null-safe). */
    public static String format(Instant instant) {
        if (instant == null) {
            return null;
        }
        return RFC3339.format(instant.truncatedTo(ChronoUnit.MILLIS));
    }

    /** Parses an RFC 3339 timestamp. */
    public static Instant parse(String value) {
        if (Texts.isBlank(value)) {
            return null;
        }
        return Instant.parse(value);
    }
}
