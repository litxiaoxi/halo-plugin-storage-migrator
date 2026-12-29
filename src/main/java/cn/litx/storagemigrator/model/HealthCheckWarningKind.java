package cn.litx.storagemigrator.model;

/**
 * Kinds of non-blocking health check warnings.
 */
public enum HealthCheckWarningKind {
    RESIDUAL_REFERENCE,
    OLD_ATTACHMENT_CHANGED,
    SCAN_SCOPE
}
