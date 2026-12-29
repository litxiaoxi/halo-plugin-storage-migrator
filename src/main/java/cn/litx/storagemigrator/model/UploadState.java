package cn.litx.storagemigrator.model;

/**
 * Transfer state of an old attachment.
 */
public enum UploadState {
    PENDING,
    UPLOADING,
    UPLOADED,
    VERIFYING,
    TRANSFERRED,
    FAILED,
    ABANDONED
}
