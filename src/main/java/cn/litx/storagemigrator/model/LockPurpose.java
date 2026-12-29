package cn.litx.storagemigrator.model;

/**
 * Purpose of the global singleton lock.
 */
public enum LockPurpose {
    MIGRATION,
    CLEANUP_RETRY
}
