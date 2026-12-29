package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.Texts;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Crash-orphan recovery for {@code RUNNING} jobs (implementation §4.5, §7.3).
 *
 * <p>New attachments are created inside {@code AttachmentService.upload},
 * so a crash between creating the attachment record and persisting
 * {@code MigrationItem.newAttachmentName} can leave annotated attachments
 * without an owning item. Recovery scans the target policy for attachments
 * annotated with {@code migration-job = jobName} + {@code migrated-from},
 * validates candidates (waiting for link status + HEAD/Range check), claims
 * the first valid one, removes invalid/extra candidates through the checked
 * failure-cleanup rules and resets items to {@code PENDING} when nothing
 * valid remains so the transfer pipeline can re-run them. Failed/abandoned
 * items' annotated matches are treated as residue and removed. Every step is
 * idempotent.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrphanRecoveryService {

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final AttachmentAccessor attachmentAccessor;
    private final AttachmentCleanupService cleanupService;
    private final TransferItemProcessor itemProcessor;
    private final TransferProgressService progressService;
    private final JobPauseCoordinator pauseCoordinator;

    /** Scans and converges all crash orphans of a RUNNING job. */
    public Mono<Void> recoverOrphans(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .flatMap(job -> {
                if (JobStatusCalculator.phaseOf(job) != JobPhase.RUNNING) {
                    return Mono.empty();
                }
                var targetPolicy = job.getSpec() == null
                    ? null : job.getSpec().getTargetPolicyName();
                return extensionOps.listItems(jobName).flatMap(items -> {
                    boolean needScan = items.stream().anyMatch(this::touchesTargetAttachments);
                    Mono<List<Attachment>> scan = needScan
                        ? attachmentAccessor.listByPolicy(targetPolicy).collectList()
                        : Mono.just(List.of());
                    return scan.flatMap(all -> {
                        var byName = new LinkedHashMap<String, Attachment>();
                        for (var attachment : all) {
                            var name = AttachmentAccessor.nameOf(attachment);
                            if (Texts.isNotBlank(name)) {
                                byName.put(name, attachment);
                            }
                        }
                        var byMigratedFrom = indexByMigratedFrom(jobName, all);
                        var sharedCache = cleanupService.newSharedObjectCache();
                        return Flux.fromIterable(items)
                            .concatMap(item -> recoverItem(job, jobName, item, targetPolicy,
                                    byName, byMigratedFrom, sharedCache)
                                .onErrorResume(error -> {
                                    log.warn("Orphan recovery failed for job {} item {}: {}",
                                        jobName, itemName(item),
                                        ErrorClassification.safeReason(error));
                                    return Mono.empty();
                                }))
                            .then();
                    });
                });
            })
            .then();
    }

    /** Whether the item could own an annotated target-policy attachment. */
    private boolean touchesTargetAttachments(MigrationItem item) {
        var state = JobStatusCalculator.stateOf(item);
        return state != UploadState.TRANSFERRED;
    }

    private Mono<Void> recoverItem(MigrationJob job, String jobName, MigrationItem snapshot,
        String jobTargetPolicy, Map<String, Attachment> byName,
        Map<String, List<Attachment>> byMigratedFrom,
        AttachmentCleanupService.SharedObjectCache sharedCache) {
        var name = itemName(snapshot);
        if (Texts.isBlank(name)) {
            return Mono.empty();
        }
        var state = JobStatusCalculator.stateOf(snapshot);
        if (state == UploadState.TRANSFERRED) {
            return Mono.empty();
        }
        if (pauseCoordinator.isInFlight(jobName, name)) {
            // An upload of this item is live in this JVM; recovery must never
            // reset, adopt or clean up items being processed right now.
            return Mono.empty();
        }
        var status = snapshot.getStatus();
        var oldAttachmentName = sourceAttachmentName(snapshot);
        var names = new LinkedHashSet<String>();
        if (status != null && Texts.isNotBlank(status.getNewAttachmentName())) {
            names.add(status.getNewAttachmentName());
        }
        for (var candidate : byMigratedFrom.getOrDefault(oldAttachmentName, List.of())) {
            var candidateName = AttachmentAccessor.nameOf(candidate);
            if (Texts.isNotBlank(candidateName)) {
                names.add(candidateName);
            }
        }
        if (state == UploadState.FAILED || state == UploadState.ABANDONED) {
            var spec = snapshot.getSpec();
            var policy = spec != null && Texts.isNotBlank(spec.getTargetPolicyName())
                ? spec.getTargetPolicyName() : jobTargetPolicy;
            return cleanupResidues(name, policy, names, sharedCache);
        }
        var candidates = new ArrayList<Attachment>();
        for (var candidateName : names) {
            var attachment = byName.get(candidateName);
            if (attachment != null) {
                candidates.add(attachment);
            }
        }
        if (candidates.isEmpty()) {
            if (state == UploadState.PENDING) {
                return Mono.empty();
            }
            return resetToPending(jobName, name);
        }
        return firstValidCandidate(job, name, candidates, 0)
            .map(java.util.Optional::of)
            .defaultIfEmpty(java.util.Optional.empty())
            .flatMap(chosen -> chosen.isPresent()
                ? claimCandidate(job, jobName, name, chosen.get(), candidates,
                    jobTargetPolicy, sharedCache)
                : rejectAllCandidates(job, jobName, name, candidates, jobTargetPolicy,
                    sharedCache));
    }

    private Mono<Attachment> firstValidCandidate(MigrationJob job, String itemName,
        List<Attachment> candidates, int index) {
        if (index >= candidates.size()) {
            return Mono.empty();
        }
        var candidate = candidates.get(index);
        return itemProcessor.evaluateCandidate(job, itemName, candidate)
            .onErrorResume(error -> Mono.just(TransferItemProcessor.CandidateEvaluation
                .invalid("evaluation_failed")))
            .flatMap(evaluation -> evaluation.valid()
                ? Mono.just(candidate)
                : firstValidCandidate(job, itemName, candidates, index + 1));
    }

    private Mono<Void> claimCandidate(MigrationJob job, String jobName, String itemName,
        Attachment chosen, List<Attachment> candidates, String jobTargetPolicy,
        AttachmentCleanupService.SharedObjectCache sharedCache) {
        var chosenName = AttachmentAccessor.nameOf(chosen);
        var extraNames = candidates.stream()
            .map(AttachmentAccessor::nameOf)
            .filter(extra -> Texts.isNotBlank(extra) && !extra.equals(chosenName))
            .toList();
        var extrasCleanup = cleanupAll(jobTargetPolicy, extraNames, sharedCache)
            .flatMap(summary -> persistCleanupSummary(jobName, itemName, summary, true));
        return extrasCleanup
            .then(Mono.defer(() -> itemProcessor.adoptAndVerify(job, itemName, chosen)))
            .flatMap(adopted -> {
                if (adopted) {
                    return Mono.empty();
                }
                // Adoption failed despite evaluation (rare race): reset to
                // PENDING only when the failed attachment was cleaned up.
                return Mono.defer(() -> client.fetch(MigrationItem.class, itemName))
                    .flatMap(latest -> {
                        var status = latest.getStatus();
                        if (status == null || status.getUploadState() != UploadState.FAILED) {
                            return Mono.empty();
                        }
                        var cleanup = status.getTargetCleanupState();
                        if (cleanup == TargetCleanupState.CLEANED
                            || cleanup == TargetCleanupState.NONE
                            || cleanup == null) {
                            return resetToPending(jobName, itemName);
                        }
                        return Mono.empty();
                    });
            })
            .then();
    }

    private Mono<Void> rejectAllCandidates(MigrationJob job, String jobName, String itemName,
        List<Attachment> candidates, String jobTargetPolicy,
        AttachmentCleanupService.SharedObjectCache sharedCache) {
        var names = candidates.stream()
            .map(AttachmentAccessor::nameOf)
            .filter(Texts::isNotBlank)
            .toList();
        return cleanupAll(jobTargetPolicy, names, sharedCache).flatMap(summary -> {
            if (summary.state() == TargetCleanupState.CLEANED || summary.state() == null) {
                return resetToPending(jobName, itemName);
            }
            return markResidueCleanupFailed(jobName, itemName, summary);
        });
    }

    private Mono<Void> cleanupResidues(String itemName, String targetPolicy,
        Set<String> names, AttachmentCleanupService.SharedObjectCache sharedCache) {
        if (names.isEmpty()) {
            return Mono.empty();
        }
        var list = new ArrayList<>(names);
        return cleanupAll(targetPolicy, list, sharedCache).flatMap(summary ->
            extensionOps.update(MigrationItem.class, itemName, current -> {
                    var status = current.ensureStatus();
                    var state = status.getUploadState();
                    if (state != UploadState.FAILED && state != UploadState.ABANDONED) {
                        return;
                    }
                    if (Texts.isBlank(status.getNewAttachmentName()) && !list.isEmpty()) {
                        status.setNewAttachmentName(list.get(0));
                    }
                    if (summary.state() != null) {
                        status.setTargetCleanupState(summary.state());
                        status.setTargetCleanupError(summary.error());
                    }
                }, ModelValidator::requireItem)
                .then());
    }

    private Mono<Void> persistCleanupSummary(String jobName, String itemName,
        CleanupSummary summary, boolean includeCleaned) {
        if (summary.state() == null) {
            return Mono.empty();
        }
        if (!includeCleaned && summary.state() == TargetCleanupState.CLEANED) {
            return Mono.empty();
        }
        return extensionOps.update(MigrationItem.class, itemName, current -> {
                var status = current.ensureStatus();
                var state = status.getUploadState();
                if (state == UploadState.TRANSFERRED) {
                    return;
                }
                status.setTargetCleanupState(summary.state());
                status.setTargetCleanupError(summary.error());
            }, ModelValidator::requireItem)
            .then();
    }

    private Mono<Void> markResidueCleanupFailed(String jobName, String itemName,
        CleanupSummary summary) {
        return extensionOps.update(MigrationItem.class, itemName, current -> {
                var status = current.ensureStatus();
                if (JobStatusCalculator.isConcluded(status.getUploadState())) {
                    return;
                }
                status.setUploadState(UploadState.FAILED);
                status.setError(ErrorInfo.of(TransferItemProcessor.UPLOAD_FAILED,
                    "残留新附件清理失败，请稍后重试"));
                status.setVerifyStatus(null);
                status.setVerifyError(null);
                status.setTargetCleanupState(summary.state() == null
                    ? TargetCleanupState.FAILED : summary.state());
                status.setTargetCleanupError(summary.error());
            }, ModelValidator::requireItem)
            .doOnNext(updated -> {
                var status = updated.getStatus();
                if (status != null) {
                    progressService.finishItem(jobName, itemName, UploadState.FAILED,
                        status.getBytesTransferred(), status.getTotalBytes());
                }
            })
            .then();
    }

    private Mono<Void> resetToPending(String jobName, String itemName) {
        return extensionOps.update(MigrationItem.class, itemName, current -> {
                var status = current.ensureStatus();
                var state = status.getUploadState() == null
                    ? UploadState.PENDING : status.getUploadState();
                if (state == UploadState.TRANSFERRED || state == UploadState.ABANDONED) {
                    return;
                }
                if (state == UploadState.FAILED
                    && status.getTargetCleanupState() != TargetCleanupState.CLEANED
                    && status.getTargetCleanupState() != TargetCleanupState.NONE) {
                    return;
                }
                status.setUploadState(UploadState.PENDING);
                status.setNewAttachmentName(null);
                status.setNewPermalink(null);
                status.setNewThumbnails(null);
                status.setVerifyStatus(null);
                status.setVerifyError(null);
                status.setSourceCheck(null);
                status.setError(null);
                status.setBytesTransferred(0L);
                status.setTargetCleanupState(TargetCleanupState.NONE);
                status.setTargetCleanupError(null);
            }, ModelValidator::requireItem)
            .doOnNext(updated -> {
                var status = updated.getStatus();
                if (status != null && status.getUploadState() == UploadState.PENDING) {
                    progressService.resetItem(jobName, itemName, status.getTotalBytes());
                }
            })
            .then();
    }

    private Mono<CleanupSummary> cleanupAll(String policy, List<String> names,
        AttachmentCleanupService.SharedObjectCache sharedCache) {
        // list input; shared cleanup helper
        var targets = names.stream()
            .filter(Texts::isNotBlank)
            .distinct()
            .toList();
        if (targets.isEmpty()) {
            return Mono.just(CleanupSummary.EMPTY);
        }
        return Flux.fromIterable(targets)
            .concatMap(attachmentName -> cleanupService
                .cleanupNewAttachmentChecked(policy, attachmentName, sharedCache)
                .onErrorResume(error -> Mono.just(new AttachmentCleanupService.CleanupResult(
                    TargetCleanupState.FAILED,
                    "cleanup_failed: " + ErrorClassification.safeReason(error)))))
            .collectList()
            .map(CleanupSummary::from);
    }

    private static Map<String, List<Attachment>> indexByMigratedFrom(String jobName,
        List<Attachment> attachments) {
        var index = new LinkedHashMap<String, List<Attachment>>();
        for (var attachment : attachments) {
            var annotations = attachment.getMetadata() == null
                ? null : attachment.getMetadata().getAnnotations();
            if (annotations == null) {
                continue;
            }
            if (!jobName.equals(annotations.get(MigrationConstants.ANNOTATION_MIGRATION_JOB))) {
                continue;
            }
            var migratedFrom = annotations.get(MigrationConstants.ANNOTATION_MIGRATED_FROM);
            if (Texts.isNotBlank(migratedFrom)) {
                index.computeIfAbsent(migratedFrom, key -> new ArrayList<>()).add(attachment);
            }
        }
        return index;
    }

    private static String itemName(MigrationItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }

    private static String sourceAttachmentName(MigrationItem item) {
        return item == null || item.getSpec() == null ? null : item.getSpec().getAttachmentName();
    }

    private record CleanupSummary(TargetCleanupState state, String error) {

        private static final CleanupSummary EMPTY = new CleanupSummary(null, null);

        private static CleanupSummary from(List<AttachmentCleanupService.CleanupResult> results) {
            if (results == null || results.isEmpty()) {
                return EMPTY;
            }
            for (var result : results) {
                if (result.state() == TargetCleanupState.FAILED) {
                    return new CleanupSummary(TargetCleanupState.FAILED, result.error());
                }
            }
            for (var result : results) {
                if (result.state() == TargetCleanupState.RETAINED_SHARED_OBJECT) {
                    return new CleanupSummary(TargetCleanupState.RETAINED_SHARED_OBJECT, null);
                }
            }
            for (var result : results) {
                if (result.state() == TargetCleanupState.CLEANED) {
                    return new CleanupSummary(TargetCleanupState.CLEANED, null);
                }
            }
            return EMPTY;
        }
    }
}
