package cn.litx.storagemigrator.web;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.model.AttachmentMigrationStatus;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.UploadState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Metadata;

class AttachmentMigrationStatusServiceTest {

    @Test
    void returnsNotMigratedWithoutLedgerOrItems() {
        assertThat(status("att-1", null, List.of(), Map.of()))
            .isEqualTo(AttachmentMigrationStatus.NOT_MIGRATED);
    }

    @Test
    void returnsMigratedForLiveGenerationAsSourceOrTarget() {
        var asSource = ledger(generation("job-1", "att-1", "new-1", false));
        var asTarget = ledger(generation("job-1", "old-1", "att-1", false));

        assertThat(status("att-1", asSource, List.of(), Map.of()))
            .isEqualTo(AttachmentMigrationStatus.MIGRATED);
        assertThat(status("att-1", asTarget, List.of(), Map.of()))
            .isEqualTo(AttachmentMigrationStatus.MIGRATED);
    }

    @Test
    void revokedGenerationIsNotMigrated() {
        var revoked = ledger(generation("job-1", "att-1", "new-1", true));
        assertThat(status("att-1", revoked, List.of(), Map.of()))
            .isEqualTo(AttachmentMigrationStatus.NOT_MIGRATED);
    }

    @Test
    void returnsInProgressForInFlightItemOfActiveJob() {
        var item = item("item-1", "job-1", "att-1", UploadState.UPLOADING, "2026-12-28T01:00:00Z");
        assertThat(status("att-1", null, List.of(item), Map.of("job-1", JobPhase.RUNNING)))
            .isEqualTo(AttachmentMigrationStatus.IN_PROGRESS);
        assertThat(status("att-1", null, List.of(item), Map.of("job-1", JobPhase.PAUSED)))
            .isEqualTo(AttachmentMigrationStatus.IN_PROGRESS);
    }

    @Test
    void inFlightItemOfTerminalJobIsNotInProgress() {
        var item = item("item-1", "job-1", "att-1", UploadState.PENDING, "2026-12-28T01:00:00Z");
        assertThat(status("att-1", null, List.of(item), Map.of("job-1", JobPhase.CANCELLED)))
            .isEqualTo(AttachmentMigrationStatus.NOT_MIGRATED);
    }

    @Test
    void returnsFailedForFailedOrAbandonedLatestItem() {
        var failed = item("item-1", "job-1", "att-1", UploadState.FAILED, "2026-12-28T01:00:00Z");
        var abandoned = item("item-2", "job-2", "att-1", UploadState.ABANDONED,
            "2026-12-28T02:00:00Z");

        assertThat(status("att-1", null, List.of(failed), Map.of("job-1", JobPhase.PARTIALLY_FAILED)))
            .isEqualTo(AttachmentMigrationStatus.FAILED);
        assertThat(status("att-1", null, List.of(abandoned),
            Map.of("job-2", JobPhase.CANCELLED)))
            .isEqualTo(AttachmentMigrationStatus.FAILED);
    }

    @Test
    void successfulGenerationWinsOverOlderFailure() {
        var failed = item("item-1", "job-1", "att-1", UploadState.FAILED, "2026-12-28T01:00:00Z");
        var migratedLedger = ledger(generation("job-2", "att-1", "new-1", false));

        assertThat(status("att-1", migratedLedger, List.of(failed),
            Map.of("job-1", JobPhase.PARTIALLY_FAILED)))
            .isEqualTo(AttachmentMigrationStatus.MIGRATED);
    }

    @Test
    void activeItemWinsOverEarlierMigration() {
        var migratedLedger = ledger(generation("job-1", "att-1", "new-1", false));
        var active = item("item-2", "job-2", "att-1", UploadState.UPLOADED,
            "2026-12-28T03:00:00Z");

        assertThat(status("att-1", migratedLedger, List.of(active),
            Map.of("job-1", JobPhase.COMPLETED, "job-2", JobPhase.RUNNING)))
            .isEqualTo(AttachmentMigrationStatus.IN_PROGRESS);
    }

    @Test
    void latestItemByCreationTimestampDecidesState() {
        var oldFailed = item("item-1", "job-1", "att-1", UploadState.FAILED,
            "2026-12-28T01:00:00Z");
        var newPending = item("item-2", "job-2", "att-1", UploadState.PENDING,
            "2026-12-28T02:00:00Z");

        assertThat(status("att-1", null, List.of(oldFailed, newPending),
            Map.of("job-1", JobPhase.PARTIALLY_FAILED, "job-2", JobPhase.RUNNING)))
            .isEqualTo(AttachmentMigrationStatus.IN_PROGRESS);
        assertThat(status("att-1", null, List.of(newPending, oldFailed),
            Map.of("job-1", JobPhase.PARTIALLY_FAILED, "job-2", JobPhase.COMPLETED)))
            .isEqualTo(AttachmentMigrationStatus.NOT_MIGRATED);

        var newFailed = item("item-3", "job-3", "att-1", UploadState.FAILED,
            "2026-12-28T03:00:00Z");
        assertThat(status("att-1", null, List.of(oldFailed, newFailed),
            Map.of("job-1", JobPhase.PARTIALLY_FAILED, "job-3", JobPhase.PARTIALLY_FAILED)))
            .isEqualTo(AttachmentMigrationStatus.FAILED);
    }

    private static AttachmentMigrationStatus status(String name,
        AttachmentMigrationState ledger, List<MigrationItem> items,
        Map<String, JobPhase> jobPhases) {
        return AttachmentMigrationStatusService.resolveStatus(name, ledger, items, jobPhases);
    }

    private static AttachmentMigrationState ledger(AttachmentMigrationState.Generation generation) {
        var ledger = new AttachmentMigrationState();
        var metadata = new Metadata();
        metadata.setName(generation.getSourceAttachmentName());
        ledger.setMetadata(metadata);
        var spec = ledger.ensureSpec();
        spec.setLineage(generation.getSourceAttachmentName());
        var generations = new ArrayList<AttachmentMigrationState.Generation>();
        generations.add(generation);
        spec.setGenerations(generations);
        return ledger;
    }

    private static AttachmentMigrationState.Generation generation(String jobName,
        String source, String target, boolean revoked) {
        var generation = new AttachmentMigrationState.Generation();
        generation.setJobName(jobName);
        generation.setSourceAttachmentName(source);
        generation.setAttachmentName(target);
        generation.setPolicyName("target-policy");
        generation.setSourcePolicyName("source-policy");
        generation.setRevoked(revoked);
        generation.setCreatedAt(Instant.parse("2026-12-28T00:00:00Z"));
        return generation;
    }

    private static MigrationItem item(String name, String jobName, String attachmentName,
        UploadState state, String createdAt) {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName(name);
        metadata.setCreationTimestamp(Instant.parse(createdAt));
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName(jobName);
        spec.setAttachmentName(attachmentName);
        spec.setSourcePolicyName("source-policy");
        spec.setTargetPolicyName("target-policy");
        item.ensureStatus().setUploadState(state);
        return item;
    }
}
