package cn.litx.storagemigrator.http;

/**
 * Result of a header-only reachability check.
 *
 * @param reachability classification
 * @param statusCode   final HTTP status code, or 0 when no response was received
 * @param reason       machine-friendly failure reason, never response content
 */
public record ProbeResult(Reachability reachability, int statusCode, String reason) {

    public boolean reachable() {
        return reachability == Reachability.REACHABLE;
    }

    public static ProbeResult reachable(int statusCode) {
        return new ProbeResult(Reachability.REACHABLE, statusCode, null);
    }

    public static ProbeResult unreachable(int statusCode, String reason) {
        return new ProbeResult(Reachability.UNREACHABLE, statusCode, reason);
    }

    public static ProbeResult unverifiable(int statusCode, String reason) {
        return new ProbeResult(Reachability.UNVERIFIABLE, statusCode, reason);
    }

    public static ProbeResult of(Reachability reachability, int statusCode, String reason) {
        return new ProbeResult(reachability, statusCode, reason);
    }
}
