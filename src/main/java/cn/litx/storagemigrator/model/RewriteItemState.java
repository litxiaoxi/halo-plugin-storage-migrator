package cn.litx.storagemigrator.model;

/**
 * State of a rewrite item. {@link #WRITING} is a crash-recovery intermediate
 * state, not a conclusion.
 */
public enum RewriteItemState {
    PENDING,
    WRITING,
    REWRITTEN,
    NO_REFERENCE,
    SKIPPED_DELETED,
    EXCLUDED,
    FAILED,
    ROLLBACK_CONFLICT,
    ROLLBACK_SKIPPED_DELETED,
    ROLLBACK_SKIPPED_USER,
    ROLLBACK_SKIPPED_UNWRITTEN,
    ROLLED_BACK
}
