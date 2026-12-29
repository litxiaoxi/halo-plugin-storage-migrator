package cn.litx.storagemigrator.model;

/**
 * What to do with new attachments after rollback or cancellation.
 */
public enum NewAttachmentDisposition {
    KEEP_NEW,
    DELETE_NEW
}
