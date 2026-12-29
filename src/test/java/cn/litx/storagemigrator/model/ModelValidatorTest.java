package cn.litx.storagemigrator.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.extension.RewriteItem;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Metadata;

class ModelValidatorTest {

    private static final Instant NOW = Instant.parse("2026-12-25T10:30:00Z");

    @Test
    void validModelsPass() {
        assertThat(ModelValidator.validate(validLock())).isEmpty();
        assertThat(ModelValidator.validate(validJob())).isEmpty();
        assertThat(ModelValidator.validate(validItem())).isEmpty();
        assertThat(ModelValidator.validate(validRewriteItem())).isEmpty();
        assertThat(ModelValidator.validate(validLedger())).isEmpty();
    }

    @Test
    void lockRequiresMandatoryFields() {
        var lock = new MigrationLock();
        lock.setMetadata(metadata("migration-lock"));
        var errors = ModelValidator.validate(lock);
        assertThat(errors).contains("spec is required");

        lock.ensureSpec().setPurpose(null);
        lock.getSpec().setCreatedAt(NOW);
        errors = ModelValidator.validate(lock);
        assertThat(errors).contains("spec.activeJobName is required", "spec.purpose is required",
            "spec.createdBy is required");

        assertThatThrownBy(() -> ModelValidator.requireLock(lock))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("MigrationLock is invalid");
    }

    @Test
    void jobValidatesRequiredFieldsAndSnapshot() {
        var job = validJob();
        job.getSpec().setSourcePolicyName("same");
        job.getSpec().setTargetPolicyName("same");
        job.getSpec().setAttachmentNames(List.of("att-1", "att-1", " "));
        job.getSpec().getOptions().setRewriteReferences(null);
        job.getSpec().getTargetPolicySnapshot().setConfigMapName(" ");
        job.getSpec().getTargetPolicySnapshot().getParsedConstraints()
            .setAllowedFileTypes(List.of("IMAGE", "UNKNOWN"));
        var status = job.ensureStatus();
        status.setPhase(JobPhase.RUNNING);
        status.setAttachmentCount(-1);
        status.setPolicyRecheck(new PolicyRecheck(null, NOW, null, null,
            List.of(new PolicyRecheck.Failure(" ", ""))));
        status.setError(ErrorInfo.of("", "msg"));

        var errors = ModelValidator.validate(job);
        assertThat(errors).contains(
            "spec.targetPolicyName must differ from spec.sourcePolicyName",
            "spec.attachmentNames must not contain blank values",
            "spec.targetPolicySnapshot.configMapName is required",
            "spec.targetPolicySnapshot.parsedConstraints.allowedFileTypes contains invalid value: UNKNOWN",
            "status.attachmentCount must not be negative",
            "status.policyRecheck.state is required",
            "status.policyRecheck.failures.attachmentName is required",
            "status.policyRecheck.failures.reason is required",
            "status.error.code is required");
    }

    @Test
    void jobRejectsDuplicateAttachmentNames() {
        var job = validJob();
        job.getSpec().setAttachmentNames(List.of("att-1", "att-1"));
        assertThat(ModelValidator.validate(job))
            .contains("spec.attachmentNames must not contain duplicates: att-1");
    }

    @Test
    void itemValidatesStatusAndChangedFields() {
        var item = validItem();
        var status = item.ensureStatus();
        status.setUploadState(null);
        status.setTargetCleanupState(null);
        status.setOldAttachmentCleanupState(null);
        status.setBytesTransferred(-5L);
        status.setSourceCheck(new SourceCheck(NOW, null, List.of("names")));
        status.setError(ErrorInfo.of("CODE", ""));

        var errors = ModelValidator.validate(item);
        assertThat(errors).contains(
            "status.uploadState is required",
            "status.targetCleanupState is required",
            "status.oldAttachmentCleanupState is required",
            "status.bytesTransferred must not be negative",
            "status.sourceCheck.status is required",
            "status.sourceCheck.changedFields contains unknown field: names",
            "status.error.message is required");
    }

    @Test
    void rewriteItemValidatesFieldsAndHashes() {
        var item = validRewriteItem();
        var status = item.ensureStatus();
        status.setState(null);
        var field = new RewriteItem.RewriteField();
        field.setPath("spec/cover");
        field.setReplacements(-1);
        field.setAttachmentNames(null);
        field.setBeforeHash("not-a-hash");
        status.setFields(List.of(field));
        status.setReplacedCount(-2);
        var conflictField = new RewriteItem.RewriteConflictField();
        conflictField.setPath("missing-slash");
        conflictField.setReason(null);
        conflictField.setExpectedHash("");
        var conflict = new RewriteItem.RewriteConflict();
        conflict.setFields(List.of(conflictField));
        status.setConflict(conflict);

        var errors = ModelValidator.validate(item);
        assertThat(errors).contains(
            "status.state is required",
            "status.fields.path must be a JSON Pointer",
            "status.fields.replacements must not be negative",
            "status.fields.attachmentNames is required",
            "status.fields.beforeHash must be a lowercase SHA-256 hex digest",
            "status.replacedCount must not be negative",
            "status.conflict.fields.path must be a JSON Pointer",
            "status.conflict.fields.reason is required",
            "status.conflict.fields.expectedHash is required");
    }

    @Test
    void rewriteItemAllowsEmptyGroupForCoreModels() {
        var item = validRewriteItem();
        item.getSpec().setGroup("");
        item.getSpec().setKind("ConfigMap");
        assertThat(ModelValidator.validate(item)).isEmpty();
    }

    @Test
    void ledgerNameMustMatchLineage() {
        var ledger = validLedger();
        ledger.setMetadata(metadata("other"));
        assertThat(ModelValidator.validate(ledger)).contains("metadata.name must equal spec.lineage");

        ledger.ensureSpec().setGenerations(List.of(new AttachmentMigrationState.Generation()));
        var errors = ModelValidator.validate(ledger);
        assertThat(errors).contains("generation.jobName is required", "generation.createdAt is required");
    }

    private static MigrationLock validLock() {
        var lock = new MigrationLock();
        lock.setMetadata(metadata("migration-lock"));
        var spec = lock.ensureSpec();
        spec.setActiveJobName("job-1");
        spec.setPurpose(LockPurpose.MIGRATION);
        spec.setCreatedAt(NOW);
        spec.setCreatedBy("admin");
        return lock;
    }

    private static MigrationJob validJob() {
        var job = new MigrationJob();
        job.setMetadata(metadata("job-1"));
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("default-policy");
        spec.setTargetPolicyName("s3-policy");
        spec.setAttachmentNames(List.of("att-1"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(true);
        spec.setOptions(options);
        spec.setTargetPolicySnapshot(new TargetPolicySnapshot("cm", 1L, 2L,
            new PolicyConstraints(1024L, List.of("IMAGE"), List.of(".png"))));
        spec.setCreatedBy("admin");
        job.ensureStatus().setPhase(JobPhase.RUNNING);
        return job;
    }

    private static MigrationItem validItem() {
        var item = new MigrationItem();
        item.setMetadata(metadata("item-1"));
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName("att-1");
        spec.setSourcePolicyName("default-policy");
        spec.setTargetPolicyName("s3-policy");
        spec.setSourceSnapshot(new SourceSnapshot("a.png", "default", "admin", "image/png", 10L,
            List.of(), "/upload/a.png", Map.of()));
        var status = item.ensureStatus();
        status.setUploadState(UploadState.PENDING);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        return item;
    }

    private static RewriteItem validRewriteItem() {
        var item = new RewriteItem();
        item.setMetadata(metadata("rewrite-1"));
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setGroup("content.halo.run");
        spec.setVersion("v1alpha1");
        spec.setKind("Post");
        spec.setName("post-1");
        spec.setAffectedAttachmentNames(List.of("att-1"));
        var status = item.ensureStatus();
        status.setState(RewriteItemState.PENDING);
        status.setReplacedCount(0);
        var field = new RewriteItem.RewriteField();
        field.setPath("/spec/cover");
        field.setReplacements(1);
        field.setAttachmentNames(List.of("att-1"));
        field.setBeforeHash("a".repeat(64));
        field.setAfterHash("b".repeat(64));
        status.setFields(List.of(field));
        return item;
    }

    private static AttachmentMigrationState validLedger() {
        var ledger = new AttachmentMigrationState();
        ledger.setMetadata(metadata("att-1"));
        var spec = ledger.ensureSpec();
        spec.setLineage("att-1");
        var generation = new AttachmentMigrationState.Generation();
        generation.setJobName("job-1");
        generation.setSourceAttachmentName("att-1");
        generation.setAttachmentName("att-2");
        generation.setPolicyName("s3-policy");
        generation.setSourcePolicyName("default-policy");
        generation.setCreatedAt(NOW);
        spec.setGenerations(List.of(generation));
        return ledger;
    }

    private static Metadata metadata(String name) {
        var metadata = new Metadata();
        metadata.setName(name);
        return metadata;
    }
}
