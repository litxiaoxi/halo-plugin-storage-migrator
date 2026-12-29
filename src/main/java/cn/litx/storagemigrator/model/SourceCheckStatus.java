package cn.litx.storagemigrator.model;

/**
 * Result of comparing the old attachment with its snapshot.
 */
public enum SourceCheckStatus {
    OK,
    MISSING,
    CHANGED
}
