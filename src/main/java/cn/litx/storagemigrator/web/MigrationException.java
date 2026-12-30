package cn.litx.storagemigrator.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

/**
 * Business exception carrying the HTTP status, stable error code, user-facing
 * message and optional structured details. Never include secrets, raw storage
 * configuration or record field contents in details.
 */
public class MigrationException extends RuntimeException {

    private final HttpStatus status;

    private final String code;

    private final Map<String, Object> details;

    public MigrationException(HttpStatus status, String code, String message, Map<String, Object> details) {
        super(message == null ? code : message);
        this.status = status;
        this.code = code;
        this.details = details == null || details.isEmpty() ? null : details;
    }

    public static Builder builder(HttpStatus status, String code) {
        return new Builder(status, code);
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }

    public ApiError toApiError() {
        return new ApiError(code, getMessage(), details);
    }

    /** Fluent builder for structured details. */
    public static final class Builder {

        private final HttpStatus status;
        private final String code;
        private String message = "";
        private final Map<String, Object> details = new LinkedHashMap<>();

        private Builder(HttpStatus status, String code) {
            this.status = status;
            this.code = code;
        }

        public Builder message(String message) {
            this.message = message;
            return this;
        }

        public Builder detail(String key, Object value) {
            if (value != null) {
                details.put(key, value);
            }
            return this;
        }

        public MigrationException build() {
            return new MigrationException(status, code, message, details);
        }
    }

    // ------------------------------------------------------------------ 400

    public static MigrationException requestInvalid(String field, String reason) {
        return builder(HttpStatus.BAD_REQUEST, ErrorCodes.REQUEST_INVALID)
            .message("请求参数不合法")
            .detail("field", field)
            .detail("reason", reason)
            .build();
    }

    // ------------------------------------------------------------------ 404

    public static MigrationException jobNotFound(String jobName) {
        return builder(HttpStatus.NOT_FOUND, ErrorCodes.JOB_NOT_FOUND)
            .message("迁移任务不存在")
            .detail("jobName", jobName)
            .build();
    }

    public static MigrationException itemNotFound(String jobName, String itemName) {
        return builder(HttpStatus.NOT_FOUND, ErrorCodes.ITEM_NOT_FOUND)
            .message("附件项不存在")
            .detail("jobName", jobName)
            .detail("itemName", itemName)
            .build();
    }

    public static MigrationException rewriteItemNotFound(String jobName, String rewriteItemName) {
        return builder(HttpStatus.NOT_FOUND, ErrorCodes.REWRITE_ITEM_NOT_FOUND)
            .message("改写项不存在")
            .detail("jobName", jobName)
            .detail("rewriteItemName", rewriteItemName)
            .build();
    }

    public static MigrationException policyNotFound(String policyName) {
        return builder(HttpStatus.NOT_FOUND, ErrorCodes.POLICY_NOT_FOUND)
            .message("存储策略不存在")
            .detail("policyName", policyName)
            .build();
    }

    public static MigrationException attachmentNotFound(String attachmentName) {
        return builder(HttpStatus.NOT_FOUND, ErrorCodes.ATTACHMENT_NOT_FOUND)
            .message("附件不存在")
            .detail("attachmentName", attachmentName)
            .build();
    }

    public static MigrationException selectionNotFound(String selectionId) {
        return builder(HttpStatus.NOT_FOUND, ErrorCodes.SELECTION_NOT_FOUND)
            .message("选择快照不存在")
            .detail("selectionId", selectionId)
            .build();
    }

    public static MigrationException analysisNotFound(String analysisId) {
        return builder(HttpStatus.NOT_FOUND, ErrorCodes.ANALYSIS_NOT_FOUND)
            .message("分析任务不存在")
            .detail("analysisId", analysisId)
            .build();
    }

    // ------------------------------------------------------------------ 409

    public static MigrationException taskAlreadyActive(String activeJobName, String phase, String purpose) {
        return builder(HttpStatus.CONFLICT, ErrorCodes.TASK_ALREADY_ACTIVE)
            .message("已有未收尾的迁移任务")
            .detail("activeJobName", activeJobName)
            .detail("phase", phase)
            .detail("purpose", purpose)
            .build();
    }

    public static MigrationException mappingConflict(List<Map<String, Object>> conflicts) {
        return builder(HttpStatus.CONFLICT, ErrorCodes.MAPPING_CONFLICT)
            .message("存在同一旧链接映射到多个新链接的冲突")
            .detail("conflicts", conflicts)
            .build();
    }

    public static MigrationException jobInvalidState(String currentPhase, String action,
        List<String> allowedPhases) {
        return builder(HttpStatus.CONFLICT, ErrorCodes.JOB_INVALID_STATE)
            .message("当前状态不允许该操作")
            .detail("currentPhase", currentPhase)
            .detail("action", action)
            .detail("allowedPhases", allowedPhases)
            .build();
    }

    public static MigrationException jobInvalidStateWithRewriteItems(String currentPhase, String action,
        List<String> allowedPhases, List<String> rewriteItemNames) {
        return builder(HttpStatus.CONFLICT, ErrorCodes.JOB_INVALID_STATE)
            .message("当前状态不允许该操作")
            .detail("currentPhase", currentPhase)
            .detail("action", action)
            .detail("allowedPhases", allowedPhases)
            .detail("rewriteItemNames", rewriteItemNames)
            .build();
    }

    public static MigrationException rollbackConflict(String rewriteItemName, Object record,
        List<Map<String, Object>> conflicts) {
        return builder(HttpStatus.CONFLICT, ErrorCodes.ROLLBACK_CONFLICT)
            .message("目标记录在迁移后被修改，需选择覆盖修改或跳过该记录")
            .detail("rewriteItemName", rewriteItemName)
            .detail("record", record)
            .detail("conflicts", conflicts)
            .build();
    }

    public static MigrationException cleanupPending(String itemName, String targetCleanupState,
        String targetCleanupError) {
        return builder(HttpStatus.CONFLICT, ErrorCodes.CLEANUP_PENDING)
            .message("上次残留的新附件尚未清理完成，请先处理残留")
            .detail("itemName", itemName)
            .detail("targetCleanupState", targetCleanupState)
            .detail("targetCleanupError", targetCleanupError)
            .build();
    }

    public static MigrationException cleanupAnotherTaskRunning(String activeJobName, String purpose,
        String phase) {
        return builder(HttpStatus.CONFLICT, ErrorCodes.CLEANUP_ANOTHER_TASK_RUNNING)
            .message("全局锁已被其他任务占用")
            .detail("activeJobName", activeJobName)
            .detail("purpose", purpose)
            .detail("phase", phase)
            .build();
    }

    // ------------------------------------------------------------------ 412

    public static MigrationException confirmHealthCheckFailed(List<?> failures, List<?> unverifiable,
        List<?> warnings) {
        return builder(HttpStatus.PRECONDITION_FAILED, ErrorCodes.CONFIRM_HEALTH_CHECK_FAILED)
            .message("健康校验未通过，不能确认无误")
            .detail("failures", failures)
            .detail("unverifiable", unverifiable)
            .detail("warnings", warnings)
            .build();
    }

    // ------------------------------------------------------------------ 422

    public static MigrationException precheckIncompatible(List<?> items) {
        return builder(HttpStatus.UNPROCESSABLE_CONTENT, ErrorCodes.PRECHECK_INCOMPATIBLE)
            .message("存在与目标策略不兼容的附件")
            .detail("items", items)
            .build();
    }

    public static MigrationException attachmentNotInSourcePolicy(List<String> attachmentNames, String reason) {
        return builder(HttpStatus.UNPROCESSABLE_CONTENT, ErrorCodes.ATTACHMENT_NOT_IN_SOURCE_POLICY)
            .message("所选附件不属于源策略或正在删除中")
            .detail("attachmentNames", attachmentNames)
            .detail("reason", reason)
            .build();
    }

    public static MigrationException dispositionRequired(String field, List<String> allowedValues) {
        return builder(HttpStatus.UNPROCESSABLE_CONTENT, ErrorCodes.DISPOSITION_REQUIRED)
            .message("缺少或非法的处置选择")
            .detail("field", field)
            .detail("allowedValues", allowedValues)
            .build();
    }

    public static MigrationException ackRequired(String field) {
        return builder(HttpStatus.UNPROCESSABLE_CONTENT, ErrorCodes.ACK_REQUIRED)
            .message("未开启改写时删除旧附件需要确认已知悉旧链接会失效")
            .detail("field", field)
            .build();
    }

    public static MigrationException unverifiableAckRequired(List<?> unverifiable) {
        return builder(HttpStatus.UNPROCESSABLE_CONTENT, ErrorCodes.UNVERIFIABLE_ACK_REQUIRED)
            .message("存在不可验证的健康校验项，需管理员显式确认")
            .detail("unverifiable", unverifiable)
            .build();
    }

    public static MigrationException confirmRequired(String action) {
        return builder(HttpStatus.UNPROCESSABLE_CONTENT, ErrorCodes.CONFIRM_REQUIRED)
            .message("管理员应急操作需要二次确认")
            .detail("action", action)
            .build();
    }

    public static MigrationException reasonRequired(String action) {
        return builder(HttpStatus.UNPROCESSABLE_CONTENT, ErrorCodes.REASON_REQUIRED)
            .message("管理员应急操作需要填写原因")
            .detail("action", action)
            .build();
    }

    // ------------------------------------------------------------------ 500

    public static MigrationException internal(String traceId) {
        return builder(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCodes.INTERNAL)
            .message("服务端内部错误")
            .detail("traceId", traceId)
            .build();
    }
}
