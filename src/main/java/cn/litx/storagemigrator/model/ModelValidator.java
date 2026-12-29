package cn.litx.storagemigrator.model;

import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.extension.RewriteItem;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import run.halo.app.extension.Extension;
import run.halo.app.extension.MetadataOperator;

/**
 * Structural validation for plugin extension models. Checks required fields,
 * value ranges, enum legality and the sanitized shape of policy/attachment
 * snapshots. Bean validation annotations only describe the OpenAPI schema;
 * these checks are the runtime guard used before persisting records.
 */
public final class ModelValidator {

    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");

    private static final Set<String> FILE_CATEGORIES =
        Set.of("ALL", "IMAGE", "SVG", "AUDIO", "VIDEO", "ARCHIVE", "DOCUMENT");

    private static final Set<String> SOURCE_CHANGE_FIELDS =
        Set.of("policyName", "displayName", "permalink", "thumbnails", "mediaType", "size");

    private ModelValidator() {
    }

    public static void requireLock(MigrationLock lock) {
        requireValid("MigrationLock", validate(lock));
    }

    public static void requireJob(MigrationJob job) {
        requireValid("MigrationJob", validate(job));
    }

    public static void requireItem(MigrationItem item) {
        requireValid("MigrationItem", validate(item));
    }

    public static void requireRewriteItem(RewriteItem item) {
        requireValid("RewriteItem", validate(item));
    }

    public static void requireLedger(AttachmentMigrationState state) {
        requireValid("AttachmentMigrationState", validate(state));
    }

    private static void requireValid(String label, List<String> errors) {
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(label + " is invalid: " + String.join("; ", errors));
        }
    }

    public static List<String> validate(MigrationLock lock) {
        var errors = new ArrayList<String>();
        if (lock == null) {
            errors.add("lock must not be null");
            return errors;
        }
        requireName(lock, errors);
        var spec = lock.getSpec();
        if (spec == null) {
            errors.add("spec is required");
            return errors;
        }
        requireText(spec.getActiveJobName(), "spec.activeJobName", errors);
        requireNonNull(spec.getPurpose(), "spec.purpose", errors);
        requireNonNull(spec.getCreatedAt(), "spec.createdAt", errors);
        requireText(spec.getCreatedBy(), "spec.createdBy", errors);
        return errors;
    }

    public static List<String> validate(MigrationJob job) {
        var errors = new ArrayList<String>();
        if (job == null) {
            errors.add("job must not be null");
            return errors;
        }
        requireName(job, errors);
        var spec = job.getSpec();
        if (spec == null) {
            errors.add("spec is required");
        } else {
            requireText(spec.getSourcePolicyName(), "spec.sourcePolicyName", errors);
            requireText(spec.getTargetPolicyName(), "spec.targetPolicyName", errors);
            if (isText(spec.getSourcePolicyName()) && isText(spec.getTargetPolicyName())
                && spec.getSourcePolicyName().equals(spec.getTargetPolicyName())) {
                errors.add("spec.targetPolicyName must differ from spec.sourcePolicyName");
            }
            validateAttachmentNames(spec.getAttachmentNames(), errors);
            if (spec.getOptions() == null) {
                errors.add("spec.options is required");
            }
            validateTargetSnapshot(spec.getTargetPolicySnapshot(), errors);
            requireText(spec.getCreatedBy(), "spec.createdBy", errors);
        }
        var status = job.getStatus();
        if (status != null) {
            requireNonNull(status.getPhase(), "status.phase", errors);
            requireNonNegative(status.getAttachmentCount(), "status.attachmentCount", errors);
            requireNonNegative(status.getTransferredCount(), "status.transferredCount", errors);
            requireNonNegative(status.getFailedCount(), "status.failedCount", errors);
            requireNonNegative(status.getAbandonedCount(), "status.abandonedCount", errors);
            requireNonNegative(status.getTotalBytes(), "status.totalBytes", errors);
            requireNonNegative(status.getTransferredBytes(), "status.transferredBytes", errors);
            requireNonNegative(status.getRewriteItemCount(), "status.rewriteItemCount", errors);
            requireNonNegative(status.getRewrittenCount(), "status.rewrittenCount", errors);
            requireNonNegative(status.getFailedRewriteItemCount(), "status.failedRewriteItemCount", errors);
            validatePolicyRecheck(status.getPolicyRecheck(), errors);
            validateHealthCheck(status.getLastHealthCheck(), errors);
            validateRollbackWarnings(status.getRollbackWarnings(), errors);
            validateError(status.getError(), "status.error", errors);
        }
        return errors;
    }

    public static List<String> validate(MigrationItem item) {
        var errors = new ArrayList<String>();
        if (item == null) {
            errors.add("item must not be null");
            return errors;
        }
        requireName(item, errors);
        var spec = item.getSpec();
        if (spec == null) {
            errors.add("spec is required");
        } else {
            requireText(spec.getJobName(), "spec.jobName", errors);
            requireText(spec.getAttachmentName(), "spec.attachmentName", errors);
            requireText(spec.getSourcePolicyName(), "spec.sourcePolicyName", errors);
            requireText(spec.getTargetPolicyName(), "spec.targetPolicyName", errors);
            var snapshot = spec.getSourceSnapshot();
            if (snapshot == null) {
                errors.add("spec.sourceSnapshot is required");
            } else {
                requireNonNegative(snapshot.getSize(), "spec.sourceSnapshot.size", errors);
                if (snapshot.getTags() != null) {
                    for (var tag : snapshot.getTags()) {
                        if (tag == null) {
                            errors.add("spec.sourceSnapshot.tags must not contain null");
                            break;
                        }
                    }
                }
                if (snapshot.getThumbnails() != null) {
                    for (var entry : snapshot.getThumbnails().entrySet()) {
                        if (!isText(entry.getKey()) || !isText(entry.getValue())) {
                            errors.add("spec.sourceSnapshot.thumbnails must not contain blank entries");
                            break;
                        }
                    }
                }
            }
        }
        var status = item.getStatus();
        if (status == null) {
            errors.add("status is required");
        } else {
            requireNonNull(status.getUploadState(), "status.uploadState", errors);
            requireNonNull(status.getTargetCleanupState(), "status.targetCleanupState", errors);
            requireNonNull(status.getOldAttachmentCleanupState(), "status.oldAttachmentCleanupState", errors);
            requireNonNegative(status.getBytesTransferred(), "status.bytesTransferred", errors);
            requireNonNegative(status.getTotalBytes(), "status.totalBytes", errors);
            var sourceCheck = status.getSourceCheck();
            if (sourceCheck != null) {
                requireNonNull(sourceCheck.getStatus(), "status.sourceCheck.status", errors);
                if (sourceCheck.getChangedFields() == null) {
                    sourceCheck.setChangedFields(List.of());
                }
                for (var field : sourceCheck.getChangedFields()) {
                    if (!SOURCE_CHANGE_FIELDS.contains(field)) {
                        errors.add("status.sourceCheck.changedFields contains unknown field: " + field);
                    }
                }
            }
            validateError(status.getError(), "status.error", errors);
        }
        return errors;
    }

    public static List<String> validate(RewriteItem item) {
        var errors = new ArrayList<String>();
        if (item == null) {
            errors.add("rewrite item must not be null");
            return errors;
        }
        requireName(item, errors);
        var spec = item.getSpec();
        if (spec == null) {
            errors.add("spec is required");
        } else {
            requireText(spec.getJobName(), "spec.jobName", errors);
            if (spec.getGroup() == null) {
                errors.add("spec.group is required");
            }
            requireText(spec.getVersion(), "spec.version", errors);
            requireText(spec.getKind(), "spec.kind", errors);
            requireText(spec.getName(), "spec.name", errors);
            if (spec.getAffectedAttachmentNames() == null) {
                errors.add("spec.affectedAttachmentNames is required");
            } else {
                for (var name : spec.getAffectedAttachmentNames()) {
                    if (!isText(name)) {
                        errors.add("spec.affectedAttachmentNames must not contain blank values");
                        break;
                    }
                }
            }
        }
        var status = item.getStatus();
        if (status == null) {
            errors.add("status is required");
        } else {
            requireNonNull(status.getState(), "status.state", errors);
            requireNonNegative(status.getReplacedCount(), "status.replacedCount", errors);
            if (status.getFields() != null) {
                for (var field : status.getFields()) {
                    validateRewriteField(field, errors);
                }
            }
            var conflict = status.getConflict();
            if (conflict != null) {
                if (conflict.getFields() == null || conflict.getFields().isEmpty()) {
                    errors.add("status.conflict.fields is required");
                } else {
                    for (var field : conflict.getFields()) {
                        if (!isText(field.getPath()) || !field.getPath().startsWith("/")) {
                            errors.add("status.conflict.fields.path must be a JSON Pointer");
                        }
                        requireNonNull(field.getReason(), "status.conflict.fields.reason", errors);
                        requireText(field.getExpectedHash(), "status.conflict.fields.expectedHash", errors);
                    }
                }
            }
            validateError(status.getError(), "status.error", errors);
        }
        return errors;
    }

    public static List<String> validate(AttachmentMigrationState state) {
        var errors = new ArrayList<String>();
        if (state == null) {
            errors.add("ledger must not be null");
            return errors;
        }
        var name = extensionName(state);
        if (!isText(name)) {
            errors.add("metadata.name is required");
        }
        var spec = state.getSpec();
        if (spec == null) {
            errors.add("spec is required");
            return errors;
        }
        requireText(spec.getLineage(), "spec.lineage", errors);
        if (isText(name) && isText(spec.getLineage()) && !name.equals(spec.getLineage())) {
            errors.add("metadata.name must equal spec.lineage");
        }
        if (spec.getGenerations() == null) {
            errors.add("spec.generations is required");
        } else {
            for (var generation : spec.getGenerations()) {
                if (generation == null) {
                    errors.add("spec.generations must not contain null");
                    continue;
                }
                requireText(generation.getJobName(), "generation.jobName", errors);
                requireText(generation.getSourceAttachmentName(), "generation.sourceAttachmentName", errors);
                requireText(generation.getAttachmentName(), "generation.attachmentName", errors);
                requireText(generation.getPolicyName(), "generation.policyName", errors);
                requireText(generation.getSourcePolicyName(), "generation.sourcePolicyName", errors);
                requireNonNull(generation.getCreatedAt(), "generation.createdAt", errors);
            }
        }
        return errors;
    }

    private static void validateAttachmentNames(List<String> names, List<String> errors) {
        if (names == null || names.isEmpty()) {
            errors.add("spec.attachmentNames is required and must not be empty");
            return;
        }
        var seen = new HashSet<String>();
        for (var name : names) {
            if (!isText(name)) {
                errors.add("spec.attachmentNames must not contain blank values");
                return;
            }
            if (!seen.add(name)) {
                errors.add("spec.attachmentNames must not contain duplicates: " + name);
            }
        }
    }

    private static void validateTargetSnapshot(TargetPolicySnapshot snapshot, List<String> errors) {
        if (snapshot == null) {
            errors.add("spec.targetPolicySnapshot is required");
            return;
        }
        requireText(snapshot.getConfigMapName(), "spec.targetPolicySnapshot.configMapName", errors);
        requireNonNull(snapshot.getPolicyVersion(), "spec.targetPolicySnapshot.policyVersion", errors);
        requireNonNull(snapshot.getConfigMapVersion(), "spec.targetPolicySnapshot.configMapVersion", errors);
        requireNonNegative(snapshot.getPolicyVersion(), "spec.targetPolicySnapshot.policyVersion", errors);
        requireNonNegative(snapshot.getConfigMapVersion(), "spec.targetPolicySnapshot.configMapVersion", errors);
        var constraints = snapshot.getParsedConstraints();
        if (constraints == null) {
            errors.add("spec.targetPolicySnapshot.parsedConstraints is required");
            return;
        }
        requireNonNegative(constraints.getMaxFileSize(), "spec.targetPolicySnapshot.parsedConstraints.maxFileSize", errors);
        if (constraints.getAllowedFileTypes() != null) {
            for (var type : constraints.getAllowedFileTypes()) {
                if (!isText(type) || !FILE_CATEGORIES.contains(type.toUpperCase(Locale.ROOT))) {
                    errors.add("spec.targetPolicySnapshot.parsedConstraints.allowedFileTypes contains invalid value: " + type);
                }
            }
        }
        if (constraints.getExtensions() != null) {
            for (var extension : constraints.getExtensions()) {
                if (!isText(extension)) {
                    errors.add("spec.targetPolicySnapshot.parsedConstraints.extensions must not contain blank values");
                    break;
                }
            }
        }
    }

    private static void validatePolicyRecheck(PolicyRecheck recheck, List<String> errors) {
        if (recheck == null) {
            return;
        }
        requireNonNull(recheck.getState(), "status.policyRecheck.state", errors);
        requireNonNegative(recheck.getPolicyVersion(), "status.policyRecheck.policyVersion", errors);
        requireNonNegative(recheck.getConfigMapVersion(), "status.policyRecheck.configMapVersion", errors);
        if (recheck.getFailures() != null) {
            for (var failure : recheck.getFailures()) {
                if (failure == null) {
                    errors.add("status.policyRecheck.failures must not contain null");
                    continue;
                }
                requireText(failure.getAttachmentName(), "status.policyRecheck.failures.attachmentName", errors);
                requireText(failure.getReason(), "status.policyRecheck.failures.reason", errors);
            }
        }
    }

    private static void validateHealthCheck(HealthCheckResult result, List<String> errors) {
        if (result == null) {
            return;
        }
        requireNonNull(result.getCheckedAt(), "status.lastHealthCheck.checkedAt", errors);
        validateIssues(result.getFailures(), "status.lastHealthCheck.failures", errors);
        validateIssues(result.getUnverifiable(), "status.lastHealthCheck.unverifiable", errors);
        if (result.getWarnings() != null) {
            for (var warning : result.getWarnings()) {
                if (warning == null) {
                    errors.add("status.lastHealthCheck.warnings must not contain null");
                    continue;
                }
                requireNonNull(warning.getKind(), "status.lastHealthCheck.warnings.kind", errors);
                requireText(warning.getMessage(), "status.lastHealthCheck.warnings.message", errors);
            }
        }
        if (result.getOldAttachmentChanges() != null) {
            for (var change : result.getOldAttachmentChanges()) {
                if (change == null) {
                    errors.add("status.lastHealthCheck.oldAttachmentChanges must not contain null");
                    continue;
                }
                requireNonNull(change.getStatus(), "status.lastHealthCheck.oldAttachmentChanges.status", errors);
            }
        }
        var preview = result.getCleanupPreview();
        if (preview != null) {
            requireNonNull(preview.getEstimatedDelete(), "status.lastHealthCheck.cleanupPreview.estimatedDelete", errors);
            requireNonNull(preview.getEstimatedRetainReferenced(),
                "status.lastHealthCheck.cleanupPreview.estimatedRetainReferenced", errors);
            requireNonNull(preview.getEstimatedRetainSharedObject(),
                "status.lastHealthCheck.cleanupPreview.estimatedRetainSharedObject", errors);
            requireNonNull(preview.getEstimatedPolicyMissing(),
                "status.lastHealthCheck.cleanupPreview.estimatedPolicyMissing", errors);
            requireText(preview.getScanScopeNote(), "status.lastHealthCheck.cleanupPreview.scanScopeNote", errors);
        }
    }

    private static void validateIssues(List<HealthCheckIssue> issues, String path, List<String> errors) {
        if (issues == null) {
            return;
        }
        for (var issue : issues) {
            if (issue == null) {
                errors.add(path + " must not contain null");
                continue;
            }
            requireText(issue.getItemName(), path + ".itemName", errors);
            requireText(issue.getAttachmentName(), path + ".attachmentName", errors);
            requireNonNull(issue.getCode(), path + ".code", errors);
            requireText(issue.getReason(), path + ".reason", errors);
        }
    }

    private static void validateRollbackWarnings(List<RollbackWarning> warnings, List<String> errors) {
        if (warnings == null) {
            return;
        }
        for (var warning : warnings) {
            if (warning == null) {
                errors.add("status.rollbackWarnings must not contain null");
                continue;
            }
            requireText(warning.getItemName(), "status.rollbackWarnings.itemName", errors);
            requireText(warning.getAttachmentName(), "status.rollbackWarnings.attachmentName", errors);
            requireNonNull(warning.getStatus(), "status.rollbackWarnings.status", errors);
        }
    }

    private static void validateRewriteField(RewriteItem.RewriteField field, List<String> errors) {
        if (field == null) {
            errors.add("status.fields must not contain null");
            return;
        }
        if (!isText(field.getPath()) || !field.getPath().startsWith("/")) {
            errors.add("status.fields.path must be a JSON Pointer");
        }
        requireNonNegative(field.getReplacements(), "status.fields.replacements", errors);
        if (field.getAttachmentNames() == null) {
            errors.add("status.fields.attachmentNames is required");
        }
        validateSha256(field.getBeforeHash(), "status.fields.beforeHash", errors);
        validateSha256(field.getAfterHash(), "status.fields.afterHash", errors);
    }

    private static void validateSha256(String hash, String path, List<String> errors) {
        if (hash != null && !SHA256_HEX.matcher(hash).matches()) {
            errors.add(path + " must be a lowercase SHA-256 hex digest");
        }
    }

    private static void validateError(ErrorInfo error, String path, List<String> errors) {
        if (error == null) {
            return;
        }
        requireText(error.getCode(), path + ".code", errors);
        requireText(error.getMessage(), path + ".message", errors);
    }

    private static void requireName(Extension extension, List<String> errors) {
        if (!isText(extensionName(extension))) {
            errors.add("metadata.name is required");
        }
    }

    private static String extensionName(Extension extension) {
        MetadataOperator metadata = extension.getMetadata();
        return metadata == null ? null : metadata.getName();
    }

    private static void requireText(String value, String path, List<String> errors) {
        if (!isText(value)) {
            errors.add(path + " is required");
        }
    }

    private static void requireNonNull(Object value, String path, List<String> errors) {
        if (value == null) {
            errors.add(path + " is required");
        }
    }

    private static void requireNonNegative(Integer value, String path, List<String> errors) {
        if (value != null && value < 0) {
            errors.add(path + " must not be negative");
        }
    }

    private static void requireNonNegative(Long value, String path, List<String> errors) {
        if (value != null && value < 0) {
            errors.add(path + " must not be negative");
        }
    }

    private static boolean isText(String value) {
        return value != null && !value.isBlank();
    }

}
