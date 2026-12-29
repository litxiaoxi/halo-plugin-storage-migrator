package cn.litx.storagemigrator.model;

/**
 * Reason why a rewritten field conflicts during rollback.
 */
public enum RewriteConflictReason {
    MODIFIED,
    MISSING,
    NOT_STRING
}
