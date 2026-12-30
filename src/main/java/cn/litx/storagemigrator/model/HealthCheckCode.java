package cn.litx.storagemigrator.model;

/**
 * Codes used by health check failures and unverifiable issues.
 */
public enum HealthCheckCode {
    NEW_ATTACHMENT_MISSING,
    NEW_URL_UNREACHABLE,
    NEW_URL_CONTENT_MISMATCH,
    NEW_URL_UNVERIFIABLE,
    REFERENCE_SCAN_FAILED
}
