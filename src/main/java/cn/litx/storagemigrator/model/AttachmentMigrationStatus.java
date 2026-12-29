package cn.litx.storagemigrator.model;

/**
 * Migration status of an attachment relative to transfer jobs. Values match
 * the API contract exactly.
 */
public enum AttachmentMigrationStatus {
    /** Never transferred successfully and not currently in progress. */
    NOT_MIGRATED,
    /** Selected by an active, non-terminal job and not yet resolved. */
    IN_PROGRESS,
    /** Latest attempt failed or was abandoned without a later success. */
    FAILED,
    /** Has a non-revoked successful transfer generation. */
    MIGRATED
}
