package cn.litx.storagemigrator.model;

/**
 * Cleanup state of the old attachment (record and source storage object).
 */
public enum OldAttachmentCleanupState {
    KEPT,
    PENDING_CLEANUP,
    DELETED,
    CLEANUP_FAILED,
    RETAINED_REFERENCED,
    RETAINED_SHARED_OBJECT,
    FORCE_REMOVED
}
