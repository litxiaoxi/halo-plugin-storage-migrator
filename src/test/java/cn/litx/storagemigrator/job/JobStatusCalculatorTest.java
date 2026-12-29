package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.OldAttachmentDisposition;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JobStatusCalculatorTest {

    private static MigrationJob job(boolean rewrite) {
        var job = new MigrationJob();
        var spec = job.ensureSpec();
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(rewrite);
        spec.setOptions(options);
        return job;
    }

    private static MigrationJob undecidedJob() {
        var job = new MigrationJob();
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(null);
        job.ensureSpec().setOptions(options);
        return job;
    }

    private static MigrationItem item(String name, UploadState state) {
        var item = new MigrationItem();
        var spec = item.ensureSpec();
        spec.setAttachmentName(name);
        var snapshot = new SourceSnapshot();
        snapshot.setSize(100L);
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(state);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        return item;
    }

    @Test
    void applyCountsAggregatesStatesAndBytes() {
        var status = new MigrationJob.Status();
        var a = item("a", UploadState.TRANSFERRED);
        a.getStatus().setBytesTransferred(100L);
        a.getStatus().setTotalBytes(100L);
        var b = item("b", UploadState.FAILED);
        var c = item("c", UploadState.ABANDONED);
        var d = item("d", UploadState.TRANSFERRED);
        d.getStatus().setTotalBytes(250L);
        d.getStatus().setBytesTransferred(200L);
        JobStatusCalculator.applyCounts(status, List.of(a, b, c, d));
        assertThat(status.getAttachmentCount()).isEqualTo(4);
        assertThat(status.getTransferredCount()).isEqualTo(2);
        assertThat(status.getFailedCount()).isEqualTo(1);
        assertThat(status.getAbandonedCount()).isEqualTo(1);
        // a=100, b=100 (snapshot size), c=100, d=250
        assertThat(status.getTotalBytes()).isEqualTo(550L);
        assertThat(status.getTransferredBytes()).isEqualTo(300L);
        assertThat(status.getInFlightCount()).isZero();
        assertThat(status.getOldAttachmentCleanupSummary()).containsEntry("KEPT", 4);
        assertThat(status.getTargetCleanupSummary()).containsEntry("NONE", 2);
        assertThat(status.getDerivedSchemaVersion())
            .isEqualTo(JobStatusCalculator.DERIVED_SCHEMA_VERSION);
    }

    @Test
    void incrementalCleanupTransitionsMatchRecountedSummaries() {
        var transferred = item("a", UploadState.TRANSFERRED);
        var failed = item("b", UploadState.FAILED);
        var status = new MigrationJob.Status();
        JobStatusCalculator.applyCounts(status, List.of(transferred, failed));

        JobStatusCalculator.applyOldCleanupTransition(status,
            OldAttachmentCleanupState.KEPT, OldAttachmentCleanupState.PENDING_CLEANUP);
        JobStatusCalculator.applyOldCleanupTransition(status,
            OldAttachmentCleanupState.PENDING_CLEANUP, OldAttachmentCleanupState.DELETED);
        transferred.getStatus().setOldAttachmentCleanupState(
            OldAttachmentCleanupState.DELETED);

        JobStatusCalculator.applyTargetCleanupTransition(status, UploadState.TRANSFERRED,
            TargetCleanupState.NONE, TargetCleanupState.PENDING);
        JobStatusCalculator.applyTargetCleanupTransition(status, UploadState.TRANSFERRED,
            TargetCleanupState.PENDING, TargetCleanupState.RETAINED_REFERENCED);
        transferred.getStatus().setTargetCleanupState(
            TargetCleanupState.RETAINED_REFERENCED);
        JobStatusCalculator.applyTargetCleanupTransition(status, UploadState.FAILED, null,
            TargetCleanupState.FAILED);
        failed.getStatus().setTargetCleanupState(TargetCleanupState.FAILED);

        var recounted = new MigrationJob.Status();
        JobStatusCalculator.applyCounts(recounted, List.of(transferred, failed));
        assertThat(status.getOldAttachmentCleanupSummary())
            .isEqualTo(recounted.getOldAttachmentCleanupSummary());
        assertThat(status.getTargetCleanupSummary())
            .isEqualTo(recounted.getTargetCleanupSummary());
    }

    @Test
    void applyCountsIncludesResidualTargetCleanupStatesOnFailedAndAbandonedItems() {
        var status = new MigrationJob.Status();
        var failed = item("a", UploadState.FAILED);
        failed.getStatus().setTargetCleanupState(TargetCleanupState.FAILED);
        var abandoned = item("b", UploadState.ABANDONED);
        abandoned.getStatus().setTargetCleanupState(TargetCleanupState.RETAINED_REFERENCED);
        var transferred = item("c", UploadState.TRANSFERRED);
        var pending = item("d", UploadState.PENDING);
        JobStatusCalculator.applyCounts(status, List.of(failed, abandoned, transferred, pending));
        assertThat(status.getTargetCleanupSummary())
            .containsEntry("FAILED", 1)
            .containsEntry("RETAINED_REFERENCED", 1)
            .containsEntry("NONE", 1)
            .doesNotContainKey("PENDING");
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.CANCELLED,
            OldAttachmentDisposition.KEEP_OLD, status.getOldAttachmentCleanupSummary(),
            status.getTargetCleanupSummary())).isTrue();
        assertThat(JobStatusCalculator.hasRetainedReferenced(
            status.getOldAttachmentCleanupSummary(), status.getTargetCleanupSummary())).isTrue();
    }

    @Test
    void applyRewriteCountsPersistsConflictAndExcludedCounts() {
        var status = new MigrationJob.Status();
        var rewritten = rewriteItem("r-1", RewriteItemState.REWRITTEN);
        var failed = rewriteItem("r-2", RewriteItemState.FAILED);
        var conflict = rewriteItem("r-3", RewriteItemState.ROLLBACK_CONFLICT);
        var excluded = rewriteItem("r-4", RewriteItemState.EXCLUDED);
        JobStatusCalculator.applyRewriteCounts(status, List.of(rewritten, failed, conflict,
            excluded));
        assertThat(status.getRewriteItemCount()).isEqualTo(4);
        assertThat(status.getRewrittenCount()).isEqualTo(1);
        assertThat(status.getFailedRewriteItemCount()).isEqualTo(1);
        assertThat(status.getRollbackConflictCount()).isEqualTo(1);
        assertThat(status.getExcludedRewriteCount()).isEqualTo(1);
    }

    @Test
    void summaryBasedCleanupFlagsMatchItemBasedFlags() {
        var oldSummary = Map.of("KEPT", 1, "CLEANUP_FAILED", 1,
            "RETAINED_REFERENCED", 1);
        var targetSummary = Map.of("CLEANED", 1);
        assertThat(JobStatusCalculator.hasRetainedReferenced(oldSummary, targetSummary))
            .isTrue();
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.COMPLETED,
            OldAttachmentDisposition.KEEP_OLD, oldSummary, targetSummary)).isTrue();
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.ROLLED_BACK,
            OldAttachmentDisposition.KEEP_OLD, oldSummary, targetSummary)).isFalse();
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.ROLLED_BACK,
            OldAttachmentDisposition.KEEP_OLD, Map.of(), Map.of("FAILED", 1))).isTrue();
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.RUNNING,
            OldAttachmentDisposition.KEEP_OLD, oldSummary, targetSummary)).isFalse();
    }

    private static RewriteItem rewriteItem(String name, RewriteItemState state) {
        var item = new RewriteItem();
        var status = item.ensureStatus();
        status.setState(state);
        return item;
    }

    @Test
    void gateTransitionsFollowSpecification() {
        var rewrite = job(true);
        assertThat(JobStatusCalculator.nextPhase(rewrite,
            List.of(item("a", UploadState.TRANSFERRED)))).contains(JobPhase.REWRITING);
        var noRewrite = job(false);
        assertThat(JobStatusCalculator.nextPhase(noRewrite,
            List.of(item("a", UploadState.TRANSFERRED)))).contains(JobPhase.AWAITING_CONFIRM);
        var undecided = undecidedJob();
        assertThat(JobStatusCalculator.nextPhase(undecided,
            List.of(item("a", UploadState.TRANSFERRED))))
            .contains(JobPhase.AWAITING_REWRITE_DECISION);
        assertThat(JobStatusCalculator.rewriteDecision(undecided)).isNull();
        undecided.ensureStatus().setRewriteReferences(true);
        assertThat(JobStatusCalculator.rewriteDecision(undecided)).isTrue();
        undecided.ensureStatus().setRewriteReferences(false);
        assertThat(JobStatusCalculator.rewriteDecision(undecided)).isFalse();
        assertThat(JobStatusCalculator.rewriteReferences(undecided)).isFalse();
        assertThat(JobStatusCalculator.nextPhase(rewrite,
            List.of(item("a", UploadState.TRANSFERRED), item("b", UploadState.FAILED))))
            .contains(JobPhase.PARTIALLY_FAILED);
        assertThat(JobStatusCalculator.nextPhase(rewrite,
            List.of(item("a", UploadState.TRANSFERRED), item("b", UploadState.PENDING))))
            .isEmpty();
        assertThat(JobStatusCalculator.nextPhase(rewrite,
            List.of(item("a", UploadState.ABANDONED), item("b", UploadState.ABANDONED))))
            .contains(JobPhase.CANCELLED);
        assertThat(JobStatusCalculator.nextPhase(rewrite,
            List.of(item("a", UploadState.TRANSFERRED), item("b", UploadState.ABANDONED))))
            .contains(JobPhase.REWRITING);
        assertThat(JobStatusCalculator.nextPhase(undecidedJob(),
            List.of(item("a", UploadState.TRANSFERRED), item("b", UploadState.ABANDONED))))
            .contains(JobPhase.AWAITING_REWRITE_DECISION);
    }

    @Test
    void sharedGateRulesTreatPauseFinalizingAsRunning() {
        var running = job(false);
        running.ensureStatus().setPhase(JobPhase.RUNNING);
        assertThat(JobStatusCalculator.isTransferPhase(running)).isTrue();
        assertThat(JobStatusCalculator.allowsCancel(running)).isTrue();
        assertThat(JobStatusCalculator.allowsRollback(running)).isTrue();
        assertThat(JobStatusCalculator.allowsAbandon(running)).isTrue();
        assertThat(JobStatusCalculator.isPauseFinalizing(running)).isFalse();

        running.getStatus().setPauseRequested(true);
        assertThat(JobStatusCalculator.isPauseFinalizing(running)).isTrue();
        assertThat(JobStatusCalculator.allowsCancel(running)).isTrue();
        assertThat(JobStatusCalculator.allowsRollback(running)).isTrue();

        var paused = job(false);
        paused.ensureStatus().setPhase(JobPhase.PAUSED);
        assertThat(JobStatusCalculator.isPauseFinalizing(paused)).isFalse();
        assertThat(JobStatusCalculator.allowsCancel(paused)).isTrue();
        assertThat(JobStatusCalculator.allowsAbandon(paused)).isTrue();

        var rewriting = job(false);
        rewriting.ensureStatus().setPhase(JobPhase.REWRITING);
        assertThat(JobStatusCalculator.isTransferPhase(rewriting)).isFalse();
        assertThat(JobStatusCalculator.allowsCancel(rewriting)).isFalse();
        assertThat(JobStatusCalculator.allowsRollback(rewriting)).isTrue();
        assertThat(JobStatusCalculator.allowsAbandon(rewriting)).isFalse();

        var cancelling = job(false);
        cancelling.ensureStatus().setPhase(JobPhase.CANCELLING);
        assertThat(JobStatusCalculator.allowsCancel(cancelling)).isFalse();
        assertThat(JobStatusCalculator.allowsRollback(cancelling)).isFalse();

        assertThat(JobStatusCalculator.isInFlight(UploadState.UPLOADING)).isTrue();
        assertThat(JobStatusCalculator.isInFlight(UploadState.UPLOADED)).isTrue();
        assertThat(JobStatusCalculator.isInFlight(UploadState.VERIFYING)).isTrue();
        assertThat(JobStatusCalculator.isInFlight(UploadState.PENDING)).isFalse();
        assertThat(JobStatusCalculator.isConcluded(UploadState.TRANSFERRED)).isTrue();
        assertThat(JobStatusCalculator.isConcluded(UploadState.ABANDONED)).isTrue();
        assertThat(JobStatusCalculator.isConcluded(UploadState.VERIFYING)).isFalse();
    }

    @Test
    void cleanupFlagsFollowTerminalTable() {
        var completed = item("a", UploadState.TRANSFERRED);
        completed.getStatus().setOldAttachmentCleanupState(
            OldAttachmentCleanupState.PENDING_CLEANUP);
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.COMPLETED,
            OldAttachmentDisposition.DELETE_OLD, List.of(completed))).isTrue();
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.AWAITING_CONFIRM,
            OldAttachmentDisposition.DELETE_OLD, List.of(completed))).isFalse();

        var cancelledNew = item("a", UploadState.TRANSFERRED);
        cancelledNew.getStatus().setTargetCleanupState(TargetCleanupState.FAILED);
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.CANCELLED, null,
            List.of(cancelledNew))).isTrue();

        var rolledBackOld = item("a", UploadState.TRANSFERRED);
        rolledBackOld.getStatus().setOldAttachmentCleanupState(
            OldAttachmentCleanupState.CLEANUP_FAILED);
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.ROLLED_BACK, null,
            List.of(rolledBackOld))).isFalse();

        var retained = item("a", UploadState.TRANSFERRED);
        retained.getStatus().setOldAttachmentCleanupState(
            OldAttachmentCleanupState.RETAINED_REFERENCED);
        assertThat(JobStatusCalculator.hasRetainedReferenced(List.of(retained))).isTrue();
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.COMPLETED,
            OldAttachmentDisposition.DELETE_OLD, List.of(retained))).isFalse();
    }

    @Test
    void abortedCleanupFlagsRequireDeleteOldForOldItemsAndCountAnnotatedResidue() {
        var oldPending = item("a", UploadState.TRANSFERRED);
        oldPending.getStatus().setOldAttachmentCleanupState(
            OldAttachmentCleanupState.PENDING_CLEANUP);
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.ABORTED,
            OldAttachmentDisposition.DELETE_OLD, List.of(oldPending))).isTrue();
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.ABORTED,
            OldAttachmentDisposition.KEEP_OLD, List.of(oldPending))).isFalse();
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.ABORTED,
            null, List.of(oldPending))).isFalse();

        var newFailed = item("b", UploadState.FAILED);
        newFailed.getStatus().setTargetCleanupState(TargetCleanupState.FAILED);
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.ABORTED,
            null, List.of(newFailed))).isTrue();

        // Annotated target residues count as pending cleanup only for ABORTED.
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.ABORTED,
            null, List.of(), true)).isTrue();
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.RUNNING,
            null, List.of(), true)).isFalse();
        assertThat(JobStatusCalculator.hasPendingCleanup(JobPhase.CANCELLED,
            null, List.of(), true)).isFalse();

        var transferred = item("c", UploadState.TRANSFERRED);
        transferred.getStatus().setNewAttachmentName("new-c");
        assertThat(JobStatusCalculator.transferredNewAttachmentNames(
            List.of(transferred, oldPending))).containsExactly("new-c");
    }
}
