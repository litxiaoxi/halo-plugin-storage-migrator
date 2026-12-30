package cn.litx.storagemigrator.extension;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.model.CleanupPreview;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.HealthCheckCode;
import cn.litx.storagemigrator.model.HealthCheckIssue;
import cn.litx.storagemigrator.model.HealthCheckResult;
import cn.litx.storagemigrator.model.HealthCheckWarning;
import cn.litx.storagemigrator.model.HealthCheckWarningKind;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.NewAttachmentDisposition;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.OldAttachmentDisposition;
import cn.litx.storagemigrator.model.PolicyConstraints;
import cn.litx.storagemigrator.model.PolicyRecheck;
import cn.litx.storagemigrator.model.PolicyRecheckState;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.model.ResidualReference;
import cn.litx.storagemigrator.model.RewriteConflictReason;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.RewriteMappingEntry;
import cn.litx.storagemigrator.model.SourceCheck;
import cn.litx.storagemigrator.model.SourceCheckStatus;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.TargetPolicySnapshot;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.model.VerifyStatus;
import cn.litx.storagemigrator.support.HaloJson;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Metadata;

class ExtensionModelSerializationTest {

    private static final Instant NOW = Instant.parse("2026-12-25T10:30:00Z");

    @Test
    void lockRoundTripsWithNumericMetadataVersion() {
        var lock = new MigrationLock();
        lock.setMetadata(metadata("migration-lock", 42L));
        var spec = lock.ensureSpec();
        spec.setActiveJobName("job-1");
        spec.setPurpose(LockPurpose.CLEANUP_RETRY);
        spec.setCreatedAt(NOW);
        spec.setCreatedBy("admin");
        spec.setLastHeartbeatAt(NOW.plusSeconds(30));

        var map = HaloJson.toMap(lock);
        assertThat(map.get("apiVersion")).isEqualTo(MigrationConstants.API_GROUP + "/" + MigrationConstants.API_VERSION);
        assertThat(map.get("kind")).isEqualTo("MigrationLock");
        @SuppressWarnings("unchecked")
        var metadata = (Map<String, Object>) map.get("metadata");
        assertThat(metadata.get("version")).isInstanceOf(Long.class).isEqualTo(42L);
        @SuppressWarnings("unchecked")
        var specMap = (Map<String, Object>) map.get("spec");
        assertThat(specMap.get("purpose")).isEqualTo("CLEANUP_RETRY");

        var restored = HaloJson.fromUnstructured(new run.halo.app.extension.Unstructured(map), MigrationLock.class);
        assertThat(restored.getMetadata().getVersion()).isEqualTo(42L);
        assertThat(restored.getSpec().getActiveJobName()).isEqualTo("job-1");
        assertThat(restored.getSpec().getPurpose()).isEqualTo(LockPurpose.CLEANUP_RETRY);
    }

    @Test
    void jobRoundTripsAllFields() {
        var job = new MigrationJob();
        job.setMetadata(metadata("job-1", 7L));
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("default-policy");
        spec.setTargetPolicyName("s3-policy");
        spec.setAttachmentNames(List.of("att-1", "att-2"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(true);
        spec.setOptions(options);
        spec.setTargetPolicySnapshot(new TargetPolicySnapshot(
            "s3-policy-config", 9L, 8L,
            new PolicyConstraints(10485760L, List.of("IMAGE", "DOCUMENT"), List.of(".jpg", ".png"))));
        spec.setCreatedBy("admin");

        var status = job.ensureStatus();
        status.setPhase(JobPhase.AWAITING_CONFIRM);
        status.setAttachmentCount(2);
        status.setTransferredCount(2);
        status.setFailedCount(0);
        status.setAbandonedCount(0);
        status.setTotalBytes(2048L);
        status.setTransferredBytes(2048L);
        status.setRewriteItemCount(1);
        status.setRewrittenCount(1);
        status.setFailedRewriteItemCount(0);
        status.setPolicyRecheck(new PolicyRecheck(PolicyRecheckState.PASSED, NOW, 8L, 9L, List.of()));
        status.setOldAttachmentDisposition(OldAttachmentDisposition.KEEP_OLD);
        status.setNewAttachmentDisposition(NewAttachmentDisposition.DELETE_NEW);
        status.setRewriteMapping(List.of(new RewriteMappingEntry(
            "https://old.example.com/upload/a.png", "https://cdn.example.com/upload/a.png", "att-1")));
        status.setLastHealthCheck(new HealthCheckResult(
            NOW, true,
            List.of(new HealthCheckIssue("item-1", "att-1", HealthCheckCode.NEW_URL_UNREACHABLE, "not found")),
            List.of(new HealthCheckIssue("item-2", "att-2", HealthCheckCode.NEW_URL_UNVERIFIABLE, "403")),
            List.of(new HealthCheckWarning(HealthCheckWarningKind.SCAN_SCOPE, "scope note", null, null, null, null, null, null)),
            List.of(new ResidualReference(new RecordRef("content.halo.run", "v1alpha1", "Post", "post-1"), "Title",
                List.of("/spec/cover"))),
            List.of(),
            new CleanupPreview(List.of("att-1"), List.of(), List.of(), List.of(), "scope note")));
        status.setRollbackWarnings(List.of());
        status.setPauseRequested(false);
        status.setPausedAt(NOW);
        status.setPausedBy("admin");
        status.setConfirmedBy("admin");
        status.setConfirmedAt(NOW);
        status.setRollbackStartedBy("admin");
        status.setRollbackStartedAt(NOW);
        status.setRollbackDispositionBy("admin");
        status.setRollbackDispositionAt(NOW);
        status.setAbortedBy("admin");
        status.setAbortedAt(NOW);
        status.setAbortReason("stuck");
        status.setAbortedFromPhase(JobPhase.RUNNING);
        status.setCancelledBy("admin");
        status.setCancelledAt(NOW);
        status.setCancelledFromPhase(JobPhase.PAUSED);
        status.setStartedAt(NOW);
        status.setFinishedAt(NOW);
        status.setLastProgressAt(NOW);
        status.setError(new ErrorInfo("migration.internal", "boom"));

        @SuppressWarnings("unchecked")
        var map = HaloJson.toMap(job);
        @SuppressWarnings("unchecked")
        var metadata = (Map<String, Object>) map.get("metadata");
        assertThat(metadata.get("version")).isInstanceOf(Long.class).isEqualTo(7L);
        @SuppressWarnings("unchecked")
        var statusMap = (Map<String, Object>) map.get("status");
        assertThat(statusMap.get("phase")).isEqualTo("AWAITING_CONFIRM");
        @SuppressWarnings("unchecked")
        var health = (Map<String, Object>) statusMap.get("lastHealthCheck");
        assertThat(health.get("passed")).isEqualTo(true);

        var restored = HaloJson.fromUnstructured(new run.halo.app.extension.Unstructured(map), MigrationJob.class);
        assertThat(restored.getMetadata().getVersion()).isEqualTo(7L);
        assertThat(restored.getSpec().getAttachmentNames()).containsExactly("att-1", "att-2");
        assertThat(restored.getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
        assertThat(restored.getStatus().getRewriteMapping()).hasSize(1);
        assertThat(restored.getStatus().getRewriteMapping().get(0).getNewUrl())
            .isEqualTo("https://cdn.example.com/upload/a.png");
        assertThat(restored.getStatus().getLastHealthCheck().getFailures().get(0).getCode())
            .isEqualTo(HealthCheckCode.NEW_URL_UNREACHABLE);
        assertThat(restored.getStatus().getLastHealthCheck().getUnverifiable().get(0).getCode())
            .isEqualTo(HealthCheckCode.NEW_URL_UNVERIFIABLE);
        assertThat(restored.getStatus().getLastHealthCheck().getWarnings().get(0).getKind())
            .isEqualTo(HealthCheckWarningKind.SCAN_SCOPE);
        assertThat(restored.getStatus().getLastHealthCheck().getResidualReferences().get(0).getFields())
            .containsExactly("/spec/cover");
        assertThat(restored.getStatus().getCancelledFromPhase()).isEqualTo(JobPhase.PAUSED);
    }

    @Test
    void itemRoundTripsAllFields() {
        var item = new MigrationItem();
        item.setMetadata(metadata("item-1", 3L));
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName("att-1");
        spec.setSourcePolicyName("default-policy");
        spec.setTargetPolicyName("s3-policy");
        spec.setSourceSnapshot(new SourceSnapshot(
            "cover.png", "default", "admin", "image/png", 102400L, List.of("blog"),
            "/upload/cover.png", Map.of("L", "/upload/thumbnails/cover.png")));

        var status = item.ensureStatus();
        status.setUploadState(UploadState.TRANSFERRED);
        status.setBytesTransferred(102400L);
        status.setTotalBytes(102400L);
        status.setNewAttachmentName("att-2");
        status.setNewPermalink("https://cdn.example.com/upload/cover.png");
        status.setNewThumbnails(Map.of("L", "https://cdn.example.com/thumbnails/cover.png"));
        status.setVerifyStatus(VerifyStatus.VERIFIED);
        status.setVerifyError(null);
        status.setSourceCheck(new SourceCheck(NOW, SourceCheckStatus.OK, List.of()));
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        status.setAbandonedBy("admin");
        status.setAbandonedAt(NOW);
        status.setError(new ErrorInfo("VERIFY_FAILED", "reason"));
        status.setOldAttachmentCleanupError(null);
        status.setForceFinalizedBy("admin");
        status.setForceFinalizedAt(NOW);
        status.setForceFinalizeReason("stuck");
        status.setForceFinalizeTarget(cn.litx.storagemigrator.model.ForceFinalizeTarget.OLD_ATTACHMENT);

        var map = HaloJson.toMap(item);
        @SuppressWarnings("unchecked")
        var statusMap = (Map<String, Object>) map.get("status");
        assertThat(statusMap.get("uploadState")).isEqualTo("TRANSFERRED");
        assertThat(statusMap.get("verifyStatus")).isEqualTo("VERIFIED");
        assertThat(statusMap.get("targetCleanupState")).isEqualTo("NONE");
        assertThat(statusMap.get("oldAttachmentCleanupState")).isEqualTo("KEPT");
        assertThat(statusMap.get("forceFinalizeTarget")).isEqualTo("OLD_ATTACHMENT");

        var restored = HaloJson.fromUnstructured(new run.halo.app.extension.Unstructured(map), MigrationItem.class);
        assertThat(restored.getSpec().getSourceSnapshot().getDisplayName()).isEqualTo("cover.png");
        assertThat(restored.getSpec().getSourceSnapshot().getSize()).isEqualTo(102400L);
        assertThat(restored.getStatus().getUploadState()).isEqualTo(UploadState.TRANSFERRED);
        assertThat(restored.getStatus().getSourceCheck().getStatus()).isEqualTo(SourceCheckStatus.OK);
        assertThat(restored.getStatus().getForceFinalizeTarget())
            .isEqualTo(cn.litx.storagemigrator.model.ForceFinalizeTarget.OLD_ATTACHMENT);
    }

    @Test
    void rewriteItemRoundTripsAllFields() {
        var item = new RewriteItem();
        item.setMetadata(metadata("rewrite-1", 5L));
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setGroup("content.halo.run");
        spec.setVersion("v1alpha1");
        spec.setKind("Post");
        spec.setName("post-1");
        spec.setDisplayLabel("示例文章");
        spec.setPermalink("/archives/example");
        spec.setAffectedAttachmentNames(List.of("att-1"));

        var status = item.ensureStatus();
        status.setState(RewriteItemState.ROLLBACK_CONFLICT);
        var field = new RewriteItem.RewriteField();
        field.setPath("/spec/cover");
        field.setReplacements(1);
        field.setAttachmentNames(List.of("att-1"));
        field.setBeforeHash("a".repeat(64));
        field.setAfterHash("b".repeat(64));
        status.setFields(List.of(field));
        var conflictField = new RewriteItem.RewriteConflictField();
        conflictField.setPath("/spec/cover");
        conflictField.setReason(RewriteConflictReason.MODIFIED);
        conflictField.setCurrentHash("c".repeat(64));
        conflictField.setExpectedHash("b".repeat(64));
        var conflict = new RewriteItem.RewriteConflict();
        conflict.setFields(List.of(conflictField));
        status.setConflict(conflict);
        status.setReplacedCount(1);
        status.setRecordVersion(12345L);
        status.setError(new ErrorInfo("REWRITE_FAILED", "conflict"));

        var map = HaloJson.toMap(item);
        @SuppressWarnings("unchecked")
        var statusMap = (Map<String, Object>) map.get("status");
        assertThat(statusMap.get("state")).isEqualTo("ROLLBACK_CONFLICT");
        @SuppressWarnings("unchecked")
        var conflictMap = (Map<String, Object>) statusMap.get("conflict");
        assertThat(conflictMap).containsKey("fields");

        var restored = HaloJson.fromUnstructured(new run.halo.app.extension.Unstructured(map), RewriteItem.class);
        assertThat(restored.getSpec().getGroup()).isEqualTo("content.halo.run");
        assertThat(restored.getSpec().getAffectedAttachmentNames()).containsExactly("att-1");
        assertThat(restored.getStatus().getState()).isEqualTo(RewriteItemState.ROLLBACK_CONFLICT);
        assertThat(restored.getStatus().getFields().get(0).getBeforeHash()).isEqualTo("a".repeat(64));
        assertThat(restored.getStatus().getConflict().getFields().get(0).getReason())
            .isEqualTo(RewriteConflictReason.MODIFIED);
        assertThat(restored.getStatus().getRecordVersion()).isEqualTo(12345L);
    }

    @Test
    void ledgerRoundTripsAllFields() {
        var ledger = new AttachmentMigrationState();
        ledger.setMetadata(metadata("att-1", 1L));
        var spec = ledger.ensureSpec();
        spec.setLineage("att-1");
        var generation = new AttachmentMigrationState.Generation();
        generation.setJobName("job-1");
        generation.setSourceAttachmentName("att-1");
        generation.setSourcePermalink("/upload/cover.png");
        generation.setSourceThumbnails(Map.of("L", "/upload/thumbnails/cover.png"));
        generation.setAttachmentName("att-2");
        generation.setPolicyName("s3-policy");
        generation.setSourcePolicyName("default-policy");
        generation.setAnnotations(Map.of("storage.halo.run/uri", "s3://bucket/key"));
        generation.setPermalink("https://cdn.example.com/upload/cover.png");
        generation.setThumbnails(Map.of("L", "https://cdn.example.com/thumbnails/cover.png"));
        generation.setRevoked(false);
        generation.setRevokedAt(null);
        generation.setCreatedAt(NOW);
        spec.setGenerations(List.of(generation));

        var map = HaloJson.toMap(ledger);
        @SuppressWarnings("unchecked")
        var specMap = (Map<String, Object>) map.get("spec");
        assertThat(specMap.get("lineage")).isEqualTo("att-1");
        assertThat((List<?>) specMap.get("generations")).hasSize(1);

        var restored = HaloJson.fromUnstructured(new run.halo.app.extension.Unstructured(map), AttachmentMigrationState.class);
        var restoredGeneration = restored.getSpec().getGenerations().get(0);
        assertThat(restoredGeneration.getAttachmentName()).isEqualTo("att-2");
        assertThat(restoredGeneration.getSourcePolicyName()).isEqualTo("default-policy");
        assertThat(restoredGeneration.getAnnotations()).containsEntry("storage.halo.run/uri", "s3://bucket/key");
        assertThat(restoredGeneration.getRevoked()).isFalse();
    }

    @Test
    void targetPolicySnapshotOnlyContainsWhitelistedKeys() {
        var snapshot = new TargetPolicySnapshot("cm-1", 2L, 3L,
            new PolicyConstraints(1024L, List.of("IMAGE"), List.of(".png")));
        var map = HaloJson.toMap(snapshot);
        assertThat(map.keySet()).containsExactlyInAnyOrder(
            "configMapName", "configMapVersion", "policyVersion", "parsedConstraints");
        @SuppressWarnings("unchecked")
        var constraints = (Map<String, Object>) map.get("parsedConstraints");
        assertThat(constraints.keySet()).containsExactlyInAnyOrder("maxFileSize", "allowedFileTypes", "extensions");
    }

    @Test
    void sourceSnapshotOnlyContainsWhitelistedKeys() {
        var snapshot = new SourceSnapshot(
            "cover.png", "default", "admin", "image/png", 102400L, List.of("blog"),
            "/upload/cover.png", Map.of("L", "/upload/thumbnails/cover.png"));
        var map = HaloJson.toMap(snapshot);
        assertThat(map.keySet()).containsExactlyInAnyOrder(
            "displayName", "groupName", "ownerName", "mediaType", "size", "tags", "permalink", "thumbnails");
        assertThat(map).doesNotContainKeys("annotations", "labels", "policyName");
    }

    @Test
    void invalidEnumValueFailsDeserialization() {
        var job = new MigrationJob();
        job.setMetadata(metadata("job-1", 1L));
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("p1");
        spec.setTargetPolicyName("p2");
        spec.setAttachmentNames(List.of("att-1"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(true);
        spec.setOptions(options);
        spec.setTargetPolicySnapshot(new TargetPolicySnapshot("cm", 1L, 1L, new PolicyConstraints()));
        spec.setCreatedBy("admin");
        var status = job.ensureStatus();
        status.setPhase(JobPhase.RUNNING);
        var map = HaloJson.toMap(job);
        @SuppressWarnings("unchecked")
        var statusMap = (Map<String, Object>) map.get("status");
        statusMap.put("phase", "NOT_A_PHASE");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> HaloJson.fromUnstructured(new run.halo.app.extension.Unstructured(map), MigrationJob.class))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void schemesBuildForAllModelsWithExpectedGvkAndPlural() {
        var lock = run.halo.app.extension.Scheme.buildFromType(MigrationLock.class);
        assertThat(lock.groupVersionKind().group()).isEqualTo(MigrationConstants.API_GROUP);
        assertThat(lock.groupVersionKind().version()).isEqualTo(MigrationConstants.API_VERSION);
        assertThat(lock.groupVersionKind().kind()).isEqualTo("MigrationLock");
        assertThat(lock.plural()).isEqualTo("migrationlocks");
        assertThat(lock.singular()).isEqualTo("migrationlock");
        assertThat(lock.openApiSchema()).isNotNull();

        var job = run.halo.app.extension.Scheme.buildFromType(MigrationJob.class);
        assertThat(job.groupVersionKind().kind()).isEqualTo("MigrationJob");
        assertThat(job.plural()).isEqualTo("migrationjobs");

        var item = run.halo.app.extension.Scheme.buildFromType(MigrationItem.class);
        assertThat(item.groupVersionKind().kind()).isEqualTo("MigrationItem");
        assertThat(item.plural()).isEqualTo("migrationitems");

        var rewrite = run.halo.app.extension.Scheme.buildFromType(RewriteItem.class);
        assertThat(rewrite.groupVersionKind().kind()).isEqualTo("RewriteItem");
        assertThat(rewrite.plural()).isEqualTo("rewriteitems");
        assertThat(rewrite.singular()).isEqualTo("rewriteitem");

        var ledger = run.halo.app.extension.Scheme.buildFromType(AttachmentMigrationState.class);
        assertThat(ledger.groupVersionKind().kind()).isEqualTo("AttachmentMigrationState");
        assertThat(ledger.plural()).isEqualTo("attachmentmigrationstates");
    }

    @Test
    void enumValuesMatchApiContract() {
        assertThat(names(JobPhase.values())).containsExactly(
            "RUNNING", "PAUSED", "PARTIALLY_FAILED", "CANCELLING", "CANCEL_CLEANING",
            "AWAITING_REWRITE_DECISION", "REWRITING", "AWAITING_CONFIRM", "CLEANING", "COMPLETED",
            "ROLLING_BACK", "ROLLBACK_AWAITING_CONFLICT", "ROLLBACK_AWAITING_CHOICE",
            "ROLLBACK_CLEANING", "ROLLED_BACK", "CANCELLED", "ABORTED");
        assertThat(names(OldAttachmentDisposition.values())).containsExactly("KEEP_OLD", "DELETE_OLD");
        assertThat(names(NewAttachmentDisposition.values())).containsExactly("KEEP_NEW", "DELETE_NEW");
        assertThat(names(UploadState.values())).containsExactly(
            "PENDING", "UPLOADING", "UPLOADED", "VERIFYING", "TRANSFERRED", "FAILED", "ABANDONED");
        assertThat(names(TargetCleanupState.values())).containsExactly(
            "NONE", "PENDING", "CLEANED", "FAILED", "RETAINED_REFERENCED", "RETAINED_SHARED_OBJECT", "FORCE_REMOVED");
        assertThat(names(OldAttachmentCleanupState.values())).containsExactly(
            "KEPT", "PENDING_CLEANUP", "DELETED", "CLEANUP_FAILED", "RETAINED_REFERENCED",
            "RETAINED_SHARED_OBJECT", "FORCE_REMOVED");
        assertThat(names(RewriteItemState.values())).containsExactly(
            "PENDING", "WRITING", "REWRITTEN", "NO_REFERENCE", "SKIPPED_DELETED", "EXCLUDED", "FAILED",
            "ROLLBACK_CONFLICT", "ROLLBACK_SKIPPED_DELETED", "ROLLBACK_SKIPPED_USER",
            "ROLLBACK_SKIPPED_UNWRITTEN", "ROLLED_BACK");
        assertThat(names(SourceCheckStatus.values())).containsExactly("OK", "MISSING", "CHANGED");
        assertThat(names(LockPurpose.values())).containsExactly("MIGRATION", "CLEANUP_RETRY");
        assertThat(names(PolicyRecheckState.values())).containsExactly("PENDING", "PASSED", "FAILED");
        assertThat(names(VerifyStatus.values())).containsExactly("VERIFIED", "UNVERIFIABLE");
        assertThat(names(RewriteConflictReason.values())).containsExactly("MODIFIED", "MISSING", "NOT_STRING");
        assertThat(names(HealthCheckCode.values())).containsExactly(
            "NEW_ATTACHMENT_MISSING", "NEW_URL_UNREACHABLE", "NEW_URL_CONTENT_MISMATCH",
            "NEW_URL_UNVERIFIABLE", "REFERENCE_SCAN_FAILED");
        assertThat(names(HealthCheckWarningKind.values())).containsExactly(
            "RESIDUAL_REFERENCE", "OLD_ATTACHMENT_CHANGED", "SCAN_SCOPE");
    }

    private static List<String> names(Enum<?>[] values) {
        return java.util.Arrays.stream(values).map(Enum::name).toList();
    }

    private static Metadata metadata(String name, long version) {
        var metadata = new Metadata();
        metadata.setName(name);
        metadata.setVersion(version);
        return metadata;
    }
}
