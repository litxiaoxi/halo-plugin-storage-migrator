package cn.litx.storagemigrator.http;

/**
 * Header-only link verification result: reachability classification plus
 * response metadata used for length and content-type comparison.
 *
 * @param reachability  classification
 * @param statusCode    final HTTP status code, or 0 on network failure
 * @param reason        machine-friendly failure reason
 * @param contentType   normalized raw Content-Type header, if any
 * @param contentLength total content length in bytes, if the server provided it
 */
public record LinkCheck(Reachability reachability, int statusCode, String reason,
    String contentType, Long contentLength) {

    public boolean reachable() {
        return reachability == Reachability.REACHABLE;
    }

    public static LinkCheck from(ProbeResult probe, String contentType, Long contentLength) {
        return new LinkCheck(probe.reachability(), probe.statusCode(), probe.reason(),
            contentType, contentLength);
    }

    public static LinkCheck error(ProbeResult probe) {
        return new LinkCheck(probe.reachability(), probe.statusCode(), probe.reason(), null, null);
    }
}
