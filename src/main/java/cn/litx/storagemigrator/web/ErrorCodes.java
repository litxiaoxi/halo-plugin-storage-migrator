package cn.litx.storagemigrator.web;

/**
 * Stable error codes shared by all Console API endpoints. Values must match
 * the API contract exactly.
 */
public final class ErrorCodes {

    public static final String REQUEST_INVALID = "migration.request.invalid";

    public static final String JOB_NOT_FOUND = "migration.job.notFound";

    public static final String ITEM_NOT_FOUND = "migration.item.notFound";

    public static final String REWRITE_ITEM_NOT_FOUND = "migration.rewriteItem.notFound";

    public static final String POLICY_NOT_FOUND = "migration.policy.notFound";

    public static final String ATTACHMENT_NOT_FOUND = "migration.attachment.notFound";

    public static final String SELECTION_NOT_FOUND = "migration.selection.notFound";

    public static final String ANALYSIS_NOT_FOUND = "migration.analysis.notFound";

    public static final String TASK_ALREADY_ACTIVE = "migration.task.alreadyActive";

    public static final String MAPPING_CONFLICT = "migration.mapping.conflict";

    public static final String JOB_INVALID_STATE = "migration.job.invalidState";

    public static final String ROLLBACK_CONFLICT = "migration.rollback.conflict";

    public static final String CLEANUP_PENDING = "migration.cleanup.pending";

    public static final String CLEANUP_ANOTHER_TASK_RUNNING = "migration.cleanup.anotherTaskRunning";

    public static final String CONFIRM_HEALTH_CHECK_FAILED = "migration.confirm.healthCheckFailed";

    public static final String PRECHECK_INCOMPATIBLE = "migration.precheck.incompatible";

    public static final String ATTACHMENT_NOT_IN_SOURCE_POLICY =
        "migration.request.attachmentNotInSourcePolicy";

    public static final String DISPOSITION_REQUIRED = "migration.job.dispositionRequired";

    public static final String ACK_REQUIRED = "migration.job.ackRequired";

    public static final String UNVERIFIABLE_ACK_REQUIRED = "migration.job.unverifiableAckRequired";

    public static final String CONFIRM_REQUIRED = "migration.job.confirmRequired";

    public static final String REASON_REQUIRED = "migration.job.reasonRequired";

    public static final String INTERNAL = "migration.internal";

    private ErrorCodes() {
    }
}
