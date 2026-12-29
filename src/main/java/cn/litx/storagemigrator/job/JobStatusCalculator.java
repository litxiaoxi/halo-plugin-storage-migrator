package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.OldAttachmentDisposition;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Pure state/count calculations for migration jobs: item counters, release
 * gate transitions and terminal cleanup flags.
 */
public final class JobStatusCalculator {

    /**
     * Version of the derived counters/cleanup summaries persisted by
     * {@link #applyCounts}. Statuses without this marker were persisted by an
     * older rule set and must be recomputed from items.
     */
    public static final int DERIVED_SCHEMA_VERSION = 1;

    private JobStatusCalculator() {
    }

    /** Recomputes item-derived counters on the job status. */
    public static void applyCounts(MigrationJob.Status status, List<MigrationItem> items) {
        if (status == null) {
            return;
        }
        var list = items == null ? List.<MigrationItem>of() : items;
        int transferred = 0;
        int failed = 0;
        int abandoned = 0;
        int inFlight = 0;
        long totalBytes = 0L;
        long transferredBytes = 0L;
        var oldSummary = new LinkedHashMap<String, Integer>();
        var targetSummary = new LinkedHashMap<String, Integer>();
        for (var item : list) {
            var itemStatus = item.getStatus();
            var state = itemStatus == null ? UploadState.PENDING : itemStatus.getUploadState();
            if (state == UploadState.TRANSFERRED) {
                transferred++;
            } else if (state == UploadState.FAILED) {
                failed++;
            } else if (state == UploadState.ABANDONED) {
                abandoned++;
            } else if (isInFlight(state)) {
                inFlight++;
            }
            var oldState = itemStatus == null || itemStatus.getOldAttachmentCleanupState() == null
                ? OldAttachmentCleanupState.KEPT
                : itemStatus.getOldAttachmentCleanupState();
            oldSummary.merge(oldState.name(), 1, Integer::sum);
            var targetState = itemStatus == null ? null : itemStatus.getTargetCleanupState();
            if (isTargetCleanupSummaryCandidate(state, targetState)) {
                targetSummary.merge((targetState == null ? TargetCleanupState.NONE : targetState)
                    .name(), 1, Integer::sum);
            }
            var itemTotal = knownTotalBytes(item);
            if (itemTotal != null) {
                totalBytes += itemTotal;
            }
            if (itemStatus != null && itemStatus.getBytesTransferred() != null
                && itemStatus.getBytesTransferred() > 0) {
                transferredBytes += itemStatus.getBytesTransferred();
            }
        }
        status.setAttachmentCount(list.size());
        status.setTransferredCount(transferred);
        status.setFailedCount(failed);
        status.setAbandonedCount(abandoned);
        status.setInFlightCount(inFlight);
        status.setOldAttachmentCleanupSummary(oldSummary);
        status.setTargetCleanupSummary(targetSummary);
        status.setDerivedSchemaVersion(DERIVED_SCHEMA_VERSION);
        status.setTotalBytes(totalBytes);
        status.setTransferredBytes(transferredBytes);
    }

    /**
     * Incrementally applies one item's old-attachment cleanup state change to
     * the persisted job summaries. No-op when the job has no persisted summary
     * baseline (legacy status falls back to item-based derivation).
     */
    public static void applyOldCleanupTransition(MigrationJob.Status status,
        OldAttachmentCleanupState from, OldAttachmentCleanupState to) {
        if (status == null || from == to) {
            return;
        }
        var summary = status.getOldAttachmentCleanupSummary();
        if (summary == null) {
            return;
        }
        var map = new LinkedHashMap<>(summary);
        adjust(map, (from == null ? OldAttachmentCleanupState.KEPT : from).name(), -1);
        adjust(map, (to == null ? OldAttachmentCleanupState.KEPT : to).name(), 1);
        status.setOldAttachmentCleanupSummary(map);
    }

    /**
     * Incrementally applies one item's target-cleanup state change to the
     * persisted job summaries, honoring the candidate rule of
     * {@link #isTargetCleanupSummaryCandidate}.
     */
    public static void applyTargetCleanupTransition(MigrationJob.Status status,
        UploadState uploadState, TargetCleanupState from, TargetCleanupState to) {
        if (status == null || from == to) {
            return;
        }
        var summary = status.getTargetCleanupSummary();
        if (summary == null) {
            return;
        }
        var map = new LinkedHashMap<>(summary);
        var state = uploadState == null ? UploadState.PENDING : uploadState;
        if (isTargetCleanupSummaryCandidate(state, from)) {
            adjust(map, (from == null ? TargetCleanupState.NONE : from).name(), -1);
        }
        if (isTargetCleanupSummaryCandidate(state, to)) {
            adjust(map, (to == null ? TargetCleanupState.NONE : to).name(), 1);
        }
        status.setTargetCleanupSummary(map);
    }

    private static void adjust(Map<String, Integer> summary, String key, int delta) {
        int next = Math.max(0, summary.getOrDefault(key, 0) + delta);
        if (next == 0) {
            summary.remove(key);
        } else {
            summary.put(key, next);
        }
    }

    /** Recomputes rewrite item counters on the job status. */
    public static void applyRewriteCounts(MigrationJob.Status status,
        List<RewriteItem> items) {
        if (status == null) {
            return;
        }
        var list = items == null ? List.<RewriteItem>of() : items;
        var states = new ArrayList<RewriteItemState>(list.size());
        for (var item : list) {
            states.add(rewriteStateOf(item));
        }
        applyRewriteStates(status, states);
    }

    /** Recomputes rewrite item counters on the job status from known states. */
    public static void applyRewriteStates(MigrationJob.Status status,
        Collection<RewriteItemState> states) {
        if (status == null) {
            return;
        }
        var list = states == null ? List.<RewriteItemState>of() : states;
        int rewritten = 0;
        int failed = 0;
        int rollbackConflict = 0;
        int excluded = 0;
        int total = 0;
        for (var state : list) {
            total++;
            if (state == RewriteItemState.REWRITTEN) {
                rewritten++;
            } else if (state == RewriteItemState.FAILED) {
                failed++;
            } else if (state == RewriteItemState.ROLLBACK_CONFLICT) {
                rollbackConflict++;
            } else if (state == RewriteItemState.EXCLUDED) {
                excluded++;
            }
        }
        status.setRewriteItemCount(total);
        status.setRewrittenCount(rewritten);
        status.setFailedRewriteItemCount(failed);
        status.setRollbackConflictCount(rollbackConflict);
        status.setExcludedRewriteCount(excluded);
    }

    public static RewriteItemState rewriteStateOf(RewriteItem item) {
        if (item == null || item.getStatus() == null || item.getStatus().getState() == null) {
            return RewriteItemState.PENDING;
        }
        return item.getStatus().getState();
    }

    /**
     * Whether a rewrite item state is a conclusion for entering
     * {@code AWAITING_CONFIRM}: {@code REWRITTEN}, {@code NO_REFERENCE},
     * {@code SKIPPED_DELETED} or {@code EXCLUDED}. {@code WRITING} is not.
     */
    public static boolean isRewriteConcluded(RewriteItemState state) {
        return state == RewriteItemState.REWRITTEN
            || state == RewriteItemState.NO_REFERENCE
            || state == RewriteItemState.SKIPPED_DELETED
            || state == RewriteItemState.EXCLUDED;
    }

    /** Known total bytes of one item: Content-Length/totalBytes or source size. */
    public static Long knownTotalBytes(MigrationItem item) {
        if (item == null) {
            return null;
        }
        var status = item.getStatus();
        if (status != null && status.getTotalBytes() != null && status.getTotalBytes() > 0) {
            return status.getTotalBytes();
        }
        var spec = item.getSpec();
        if (spec != null && spec.getSourceSnapshot() != null
            && spec.getSourceSnapshot().getSize() != null
            && spec.getSourceSnapshot().getSize() > 0) {
            return spec.getSourceSnapshot().getSize();
        }
        return null;
    }

    /**
     * Evaluates the transfer gate. Returns empty when the job should remain
     * RUNNING (items not concluded yet).
     */
    public static Optional<JobPhase> nextPhase(MigrationJob job, List<MigrationItem> items) {
        var list = items == null ? List.<MigrationItem>of() : items;
        boolean anyFailed = false;
        boolean allConcluded = !list.isEmpty();
        int transferred = 0;
        for (var item : list) {
            var state = stateOf(item);
            if (state == UploadState.FAILED) {
                anyFailed = true;
            }
            if (state == UploadState.TRANSFERRED) {
                transferred++;
            }
            if (state != UploadState.TRANSFERRED && state != UploadState.ABANDONED) {
                allConcluded = false;
            }
        }
        if (anyFailed) {
            return Optional.of(JobPhase.PARTIALLY_FAILED);
        }
        if (!allConcluded) {
            return Optional.empty();
        }
        if (transferred == 0) {
            return Optional.of(JobPhase.CANCELLED);
        }
        var decision = rewriteDecision(job);
        if (decision == null) {
            return Optional.of(JobPhase.AWAITING_REWRITE_DECISION);
        }
        return Optional.of(decision ? JobPhase.REWRITING : JobPhase.AWAITING_CONFIRM);
    }

    /**
     * Post-transfer rewrite decision, or {@code null} when not decided yet.
     * Jobs created before the post-transfer decision flow stored their choice
     * on {@code spec.options.rewriteReferences}; that value is honoured when
     * {@code status.rewriteReferences} is absent.
     */
    public static Boolean rewriteDecision(MigrationJob job) {
        if (job == null) {
            return null;
        }
        var status = job.getStatus();
        if (status != null && status.getRewriteReferences() != null) {
            return status.getRewriteReferences();
        }
        if (job.getSpec() == null || job.getSpec().getOptions() == null) {
            return null;
        }
        return job.getSpec().getOptions().getRewriteReferences();
    }

    /** Whether link rewriting is known to be enabled. */
    public static boolean rewriteReferences(MigrationJob job) {
        return Boolean.TRUE.equals(rewriteDecision(job));
    }

    /** Whether the post-transfer rewrite decision is still pending. */
    public static boolean isRewriteDecisionPending(MigrationJob job) {
        return phaseOf(job) == JobPhase.AWAITING_REWRITE_DECISION;
    }

    public static UploadState stateOf(MigrationItem item) {
        if (item == null || item.getStatus() == null || item.getStatus().getUploadState() == null) {
            return UploadState.PENDING;
        }
        return item.getStatus().getUploadState();
    }

    /** Whether an item is currently being processed by the transfer pipeline. */
    public static boolean isInFlight(UploadState state) {
        return state == UploadState.UPLOADING
            || state == UploadState.UPLOADED
            || state == UploadState.VERIFYING;
    }

    /** Whether an item reached a concluded state (success, failed or abandoned). */
    public static boolean isConcluded(UploadState state) {
        return state == UploadState.TRANSFERRED
            || state == UploadState.FAILED
            || state == UploadState.ABANDONED;
    }

    /**
     * Transfer-stage phase, including a RUNNING job with {@code pauseRequested}
     * that is still waiting for in-flight uploads to settle.
     */
    public static boolean isTransferPhase(MigrationJob job) {
        var phase = phaseOf(job);
        return phase == JobPhase.RUNNING || phase == JobPhase.PAUSED
            || phase == JobPhase.PARTIALLY_FAILED;
    }

    /** RUNNING with {@code pauseRequested=true}: pause accepted, settling in-flight items. */
    public static boolean isPauseFinalizing(MigrationJob job) {
        var status = job == null ? null : job.getStatus();
        return status != null && status.getPhase() == JobPhase.RUNNING
            && Boolean.TRUE.equals(status.getPauseRequested());
    }

    /**
     * Shared acceptance rule for cancel: RUNNING (including pause finalizing)
     * and PAUSED/PARTIALLY_FAILED.
     */
    public static boolean allowsCancel(MigrationJob job) {
        var phase = phaseOf(job);
        return phase == JobPhase.RUNNING || phase == JobPhase.PAUSED
            || phase == JobPhase.PARTIALLY_FAILED;
    }

    /**
     * Shared acceptance rule for rollback: RUNNING (including pause finalizing),
     * PAUSED, PARTIALLY_FAILED, REWRITING and AWAITING_CONFIRM.
     */
    public static boolean allowsRollback(MigrationJob job) {
        var phase = phaseOf(job);
        return phase == JobPhase.RUNNING || phase == JobPhase.PAUSED
            || phase == JobPhase.PARTIALLY_FAILED || phase == JobPhase.REWRITING
            || phase == JobPhase.AWAITING_CONFIRM;
    }

    /** Shared acceptance rule for abandoning failed items. */
    public static boolean allowsAbandon(MigrationJob job) {
        return isTransferPhase(job);
    }

    public static JobPhase phaseOf(MigrationJob job) {
        if (job == null || job.getStatus() == null) {
            return null;
        }
        return job.getStatus().getPhase();
    }

    /** Terminal retryable-cleanup flag per API contract. */
    public static boolean hasPendingCleanup(JobPhase phase, OldAttachmentDisposition oldDisposition,
        List<MigrationItem> items) {
        return hasPendingCleanup(phase, oldDisposition, items, false);
    }

    /**
     * Terminal retryable-cleanup flag per implementation §6.6. For
     * {@code ABORTED} the old-attachment branch only applies when the job
     * disposed old attachments with {@code DELETE_OLD}; annotated target
     * residues discovered by scanning count as pending cleanup as well.
     */
    public static boolean hasPendingCleanup(JobPhase phase, OldAttachmentDisposition oldDisposition,
        List<MigrationItem> items, boolean annotatedResidue) {
        if (phase == null || !phase.isTerminal()) {
            return false;
        }
        if (items != null) {
            for (var item : items) {
                var status = item.getStatus();
                if (status == null) {
                    continue;
                }
                boolean oldRetryable = isOldRetryable(status.getOldAttachmentCleanupState());
                boolean newRetryable = isNewRetryable(status.getTargetCleanupState());
                switch (phase) {
                    case COMPLETED -> {
                        if (oldRetryable || newRetryable) {
                            return true;
                        }
                    }
                    case ABORTED -> {
                        if ((oldDisposition == OldAttachmentDisposition.DELETE_OLD && oldRetryable)
                            || newRetryable) {
                            return true;
                        }
                    }
                    case ROLLED_BACK, CANCELLED -> {
                        if (newRetryable) {
                            return true;
                        }
                    }
                    default -> {
                        // Non-terminal phases never report pending cleanup.
                    }
                }
            }
        }
        return phase == JobPhase.ABORTED && annotatedResidue;
    }

    public static boolean hasRetainedReferenced(List<MigrationItem> items) {
        if (items == null) {
            return false;
        }
        for (var item : items) {
            var status = item.getStatus();
            if (status == null) {
                continue;
            }
            if (status.getOldAttachmentCleanupState() == OldAttachmentCleanupState.RETAINED_REFERENCED
                || status.getTargetCleanupState() == TargetCleanupState.RETAINED_REFERENCED) {
                return true;
            }
        }
        return false;
    }

    /**
     * Summary-based variant of {@link #hasPendingCleanup(JobPhase,
     * OldAttachmentDisposition, List)} using persisted cleanup summaries.
     */
    public static boolean hasPendingCleanup(JobPhase phase,
        OldAttachmentDisposition oldDisposition, Map<String, Integer> oldSummary,
        Map<String, Integer> targetSummary) {
        if (phase == null || !phase.isTerminal()) {
            return false;
        }
        boolean oldRetryable = hasAny(oldSummary,
            OldAttachmentCleanupState.PENDING_CLEANUP.name(),
            OldAttachmentCleanupState.CLEANUP_FAILED.name(),
            OldAttachmentCleanupState.RETAINED_SHARED_OBJECT.name());
        boolean newRetryable = hasAny(targetSummary,
            TargetCleanupState.PENDING.name(),
            TargetCleanupState.FAILED.name(),
            TargetCleanupState.RETAINED_SHARED_OBJECT.name());
        return switch (phase) {
            case COMPLETED -> oldRetryable || newRetryable;
            case ABORTED -> (oldDisposition == OldAttachmentDisposition.DELETE_OLD && oldRetryable)
                || newRetryable;
            case ROLLED_BACK, CANCELLED -> newRetryable;
            default -> false;
        };
    }

    /** Summary-based variant of {@link #hasRetainedReferenced(List)}. */
    public static boolean hasRetainedReferenced(Map<String, Integer> oldSummary,
        Map<String, Integer> targetSummary) {
        return hasAny(oldSummary, OldAttachmentCleanupState.RETAINED_REFERENCED.name())
            || hasAny(targetSummary, TargetCleanupState.RETAINED_REFERENCED.name());
    }

    private static boolean hasAny(Map<String, Integer> summary, String... keys) {
        if (summary == null || summary.isEmpty()) {
            return false;
        }
        for (var key : keys) {
            var count = summary.get(key);
            if (count != null && count > 0) {
                return true;
            }
        }
        return false;
    }

    /** Names of new attachments recorded by TRANSFERRED items (never residues). */
    public static java.util.Set<String> transferredNewAttachmentNames(
        List<MigrationItem> items) {
        var names = new java.util.LinkedHashSet<String>();
        if (items == null) {
            return names;
        }
        for (var item : items) {
            if (stateOf(item) != UploadState.TRANSFERRED) {
                continue;
            }
            var status = item.getStatus();
            if (status != null && status.getNewAttachmentName() != null
                && !status.getNewAttachmentName().isBlank()) {
                names.add(status.getNewAttachmentName());
            }
        }
        return names;
    }

    public static boolean isOldRetryable(OldAttachmentCleanupState state) {
        return state == OldAttachmentCleanupState.PENDING_CLEANUP
            || state == OldAttachmentCleanupState.CLEANUP_FAILED
            || state == OldAttachmentCleanupState.RETAINED_SHARED_OBJECT;
    }

    /**
     * Whether an old-attachment cleanup state is retryable for the given
     * terminal phase per implementation §6.6 (without the administrator
     * {@code includeRetainedReferenced} extension).
     */
    public static boolean isOldRetryableForPhase(JobPhase phase,
        OldAttachmentDisposition oldDisposition, OldAttachmentCleanupState state) {
        if (phase == null || state == null) {
            return false;
        }
        if (phase == JobPhase.COMPLETED) {
            return isOldRetryable(state);
        }
        if (phase == JobPhase.ABORTED) {
            return oldDisposition == OldAttachmentDisposition.DELETE_OLD
                && isOldRetryable(state);
        }
        return false;
    }

    public static boolean isNewRetryable(TargetCleanupState state) {
        return state == TargetCleanupState.PENDING
            || state == TargetCleanupState.FAILED
            || state == TargetCleanupState.RETAINED_SHARED_OBJECT;
    }

    /**
     * Whether an item contributes to {@code targetCleanupSummary}: every
     * {@code TRANSFERRED} item, plus non-transferred items that still carry a
     * retryable or retained-referenced residual target cleanup state. This
     * keeps the summary-based cleanup flags consistent with the item-based
     * variants in {@link #hasPendingCleanup} and {@link #hasRetainedReferenced}.
     */
    public static boolean isTargetCleanupSummaryCandidate(UploadState state,
        TargetCleanupState targetCleanupState) {
        if (state == UploadState.TRANSFERRED) {
            return true;
        }
        return isNewRetryable(targetCleanupState)
            || targetCleanupState == TargetCleanupState.RETAINED_REFERENCED;
    }
}
