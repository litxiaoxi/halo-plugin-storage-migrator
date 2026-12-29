package cn.litx.storagemigrator.http;

/**
 * Safe HTTP client failure carrying a machine-friendly reason code.
 */
public class SafeHttpException extends RuntimeException {

    public static final String MAX_BYTES_EXCEEDED = "max_bytes_exceeded";
    public static final String IDLE_TIMEOUT = "idle_timeout";
    public static final String TOTAL_TIMEOUT = "total_timeout";
    public static final String TOO_MANY_REDIRECTS = "too_many_redirects";
    public static final String INVALID_REDIRECT = "invalid_redirect";
    public static final String INVALID_URL = "invalid_url";
    public static final String BLOCKED_ADDRESS = "blocked_address";

    private final String reason;

    public SafeHttpException(String reason, String message) {
        super(message);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
