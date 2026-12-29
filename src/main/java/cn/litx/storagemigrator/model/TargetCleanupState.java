package cn.litx.storagemigrator.model;

/**
 * Cleanup state of the new attachment (record and target storage object).
 */
public enum TargetCleanupState {
    NONE,
    PENDING,
    CLEANED,
    FAILED,
    RETAINED_REFERENCED,
    RETAINED_SHARED_OBJECT,
    FORCE_REMOVED
}
