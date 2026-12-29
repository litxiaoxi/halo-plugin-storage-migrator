package cn.litx.storagemigrator.config;

import java.util.List;

/**
 * Normalized transfer settings read from {@code storage-migrator-config}.
 *
 * @param concurrency           attachment transfer concurrency, 1..10, default 3
 * @param rateLimitMbPerSecond  task-wide aggregate download rate limit in MB/s
 *                              (1 MB = 1048576 bytes); 0 means unlimited;
 *                              non-zero values are within 1..1024
 */
public record TransferSettings(int concurrency, int rateLimitMbPerSecond) {

    public static final int DEFAULT_CONCURRENCY = 3;
    public static final int MIN_CONCURRENCY = 1;
    public static final int MAX_CONCURRENCY = 10;

    public static final int UNLIMITED_RATE_MB = 0;
    public static final int MIN_RATE_LIMIT_MB = 1;
    public static final int MAX_RATE_LIMIT_MB = 1024;
    public static final long BYTES_PER_MB = 1024L * 1024L;

    public TransferSettings {
        if (concurrency < MIN_CONCURRENCY || concurrency > MAX_CONCURRENCY) {
            throw new IllegalArgumentException("concurrency must be within 1..10");
        }
        if (rateLimitMbPerSecond < UNLIMITED_RATE_MB || rateLimitMbPerSecond > MAX_RATE_LIMIT_MB) {
            throw new IllegalArgumentException("rateLimitMbPerSecond is out of range");
        }
    }

    public static TransferSettings defaults() {
        return new TransferSettings(DEFAULT_CONCURRENCY, UNLIMITED_RATE_MB);
    }

    /**
     * Normalizes raw setting values with safe fallback: invalid concurrency
     * falls back to the default; missing, zero or invalid rate limit falls back
     * to unlimited.
     *
     * @param rawConcurrency      raw concurrency value (may be null/invalid)
     * @param rawRateLimitMb      raw rate limit value in MB/s (may be null/invalid)
     * @param warnings            optional collector for fallback diagnostics
     */
    public static TransferSettings normalize(Integer rawConcurrency, Integer rawRateLimitMb,
        List<String> warnings) {
        int concurrency = DEFAULT_CONCURRENCY;
        if (rawConcurrency != null) {
            if (rawConcurrency >= MIN_CONCURRENCY && rawConcurrency <= MAX_CONCURRENCY) {
                concurrency = rawConcurrency;
            } else if (warnings != null) {
                warnings.add("transfer.concurrency out of range, using default " + DEFAULT_CONCURRENCY);
            }
        }
        int rateLimitMb = UNLIMITED_RATE_MB;
        if (rawRateLimitMb != null && rawRateLimitMb != UNLIMITED_RATE_MB) {
            if (rawRateLimitMb >= MIN_RATE_LIMIT_MB && rawRateLimitMb <= MAX_RATE_LIMIT_MB) {
                rateLimitMb = rawRateLimitMb;
            } else if (warnings != null) {
                warnings.add("transfer.rateLimitPerSecond invalid (MB/s), treating as unlimited");
            }
        }
        return new TransferSettings(concurrency, rateLimitMb);
    }

    public boolean rateLimited() {
        return rateLimitMbPerSecond > UNLIMITED_RATE_MB;
    }

    /** Converts the MB/s setting to bytes per second for stream throttling. */
    public long rateLimitBytesPerSecond() {
        return rateLimitMbPerSecond * BYTES_PER_MB;
    }
}
