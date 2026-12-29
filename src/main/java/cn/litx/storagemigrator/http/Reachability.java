package cn.litx.storagemigrator.http;

/**
 * Classification of an outbound link check:
 * 2xx is reachable, 404/410 is explicitly unreachable, everything else
 * (401/403/405/429/5xx, timeouts, TLS failures) is unverifiable.
 */
public enum Reachability {
    REACHABLE,
    UNREACHABLE,
    UNVERIFIABLE
}
