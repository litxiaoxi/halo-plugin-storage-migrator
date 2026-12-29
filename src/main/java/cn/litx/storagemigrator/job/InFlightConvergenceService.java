package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.Texts;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Shared convergence capability for cancellation (implementation §6.8 step 2)
 * and rollback: waits for in-flight uploads to settle (bounded by a timeout),
 * then resolves uncertain items by scanning the target policy for attachments
 * tagged with {@code migration-job} + {@code migrated-from}. A valid matching
 * attachment is claimed and verified; invalid or extra attachments are removed
 * through the checked failure-cleanup rules.
 */
@Service
@Slf4j
public class InFlightConvergenceService {

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(250);
    public static final String UPLOAD_INTERRUPTED_MESSAGE = "任务取消，上传已中止";

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final TransferItemProcessor itemProcessor;
    private final AttachmentCleanupService cleanupService;
    private final AttachmentAccessor attachmentAccessor;
    private final JobPauseCoordinator pauseCoordinator;
    private final Duration timeout;
    private final Duration pollInterval;

    @Autowired
    public InFlightConvergenceService(ReactiveExtensionClient client, ExtensionOps extensionOps,
        TransferItemProcessor itemProcessor, AttachmentCleanupService cleanupService,
        AttachmentAccessor attachmentAccessor, JobPauseCoordinator pauseCoordinator) {
        this(client, extensionOps, itemProcessor, cleanupService, attachmentAccessor,
            pauseCoordinator, DEFAULT_TIMEOUT, DEFAULT_POLL_INTERVAL);
    }

    InFlightConvergenceService(ReactiveExtensionClient client, ExtensionOps extensionOps,
        TransferItemProcessor itemProcessor, AttachmentCleanupService cleanupService,
        AttachmentAccessor attachmentAccessor, JobPauseCoordinator pauseCoordinator,
        Duration timeout, Duration pollInterval) {
        this.client = client;
        this.extensionOps = extensionOps;
        this.itemProcessor = itemProcessor;
        this.cleanupService = cleanupService;
        this.attachmentAccessor = attachmentAccessor;
        this.pauseCoordinator = pauseCoordinator;
        this.timeout = timeout;
        this.pollInterval = pollInterval;
    }

    /**
     * Converges all in-flight/uncertain uploads of the job. Returns true when
     * no uncertain item remains; false when an in-process upload is still
     * active after the timeout and the caller must retry later.
     */
    public Mono<Boolean> converge(String jobName) {
        if (Texts.isBlank(jobName)) {
            return Mono.just(true);
        }
        return client.fetch(MigrationJob.class, jobName)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(jobOpt -> {
                if (jobOpt.isEmpty()) {
                    return Mono.just(true);
                }
                long deadlineNanos = System.nanoTime() + timeout.toNanos();
                return waitAndResolve(jobOpt.get(), jobName, deadlineNanos);
            });
    }

    private Mono<Boolean> waitAndResolve(MigrationJob job, String jobName, long deadlineNanos) {
        return extensionOps.listItems(jobName).flatMap(items -> {
            var uncertain = new ArrayList<MigrationItem>();
            for (var item : items) {
                if (isUncertain(jobName, item)) {
                    uncertain.add(item);
                }
            }
            if (uncertain.isEmpty()) {
                return Mono.just(true);
            }
            boolean anyInProcess = uncertain.stream()
                .anyMatch(item -> pauseCoordinator.isInFlight(jobName, itemName(item)));
            if (anyInProcess) {
                if (System.nanoTime() < deadlineNanos) {
                    return Mono.delay(pollInterval)
                        .then(Mono.defer(() -> waitAndResolve(job, jobName, deadlineNanos)));
                }
                // An upload is still running in this process; never claim or
                // delete underneath it. The caller retries later.
                return Mono.just(false);
            }
            return resolveUncertain(job, jobName, uncertain)
                .then(extensionOps.listItems(jobName))
                .map(latest -> latest.stream().noneMatch(item -> isUncertain(jobName, item)));
        });
    }

    private boolean isUncertain(String jobName, MigrationItem item) {
        var state = JobStatusCalculator.stateOf(item);
        return JobStatusCalculator.isInFlight(state)
            || pauseCoordinator.isInFlight(jobName, itemName(item));
    }

    private Mono<Void> resolveUncertain(MigrationJob job, String jobName,
        List<MigrationItem> uncertain) {
        var targetPolicy = job.getSpec() == null ? null : job.getSpec().getTargetPolicyName();
        return attachmentAccessor.listByPolicy(targetPolicy)
            .collectList()
            .flatMap(all -> {
                var byOldAttachment = indexByMigratedFrom(jobName, all);
                var sharedCache = cleanupService.newSharedObjectCache();
                return Flux.fromIterable(uncertain)
                    .concatMap(snapshot -> resolveOne(job, jobName, snapshot,
                            byOldAttachment.getOrDefault(sourceAttachmentName(snapshot),
                                List.of()), sharedCache)
                        .onErrorResume(error -> {
                            logFailure(snapshot, jobName, error);
                            return Mono.empty();
                        }))
                    .then();
            });
    }

    private Mono<Void> resolveOne(MigrationJob job, String jobName, MigrationItem snapshot,
        List<Attachment> candidates, AttachmentCleanupService.SharedObjectCache sharedCache) {
        var name = itemName(snapshot);
        if (Texts.isBlank(name)) {
            return Mono.empty();
        }
        return client.fetch(MigrationItem.class, name)
            .switchIfEmpty(Mono.empty())
            .flatMap(latest -> {
                if (!isUncertain(jobName, latest)
                    || pauseCoordinator.isInFlight(jobName, name)) {
                    return Mono.empty();
                }
                return resolveLatest(job, latest, candidates, sharedCache);
            });
    }

    private Mono<Void> resolveLatest(MigrationJob job, MigrationItem item,
        List<Attachment> candidates, AttachmentCleanupService.SharedObjectCache sharedCache) {
        var name = itemName(item);
        var spec = item.getSpec();
        var targetPolicy = spec == null ? null : spec.getTargetPolicyName();
        if (Texts.isBlank(targetPolicy) && job.getSpec() != null) {
            targetPolicy = job.getSpec().getTargetPolicyName();
        }
        final String policy = targetPolicy;
        var matching = candidates.stream()
            .filter(att -> belongsToTargetPolicy(att, policy))
            .sorted(candidateOrder(item))
            .toList();
        var chosen = matching.stream()
            .filter(att -> !AttachmentAccessor.isTerminating(att))
            .findFirst()
            .orElse(null);
        if (chosen != null) {
            final String chosenName = attachmentName(chosen);
            var extraNames = matching.stream()
                .map(InFlightConvergenceService::attachmentName)
                .filter(extra -> Texts.isNotBlank(extra) && !extra.equals(chosenName))
                .toList();
            return cleanupAll(policy, extraNames, sharedCache)
                .flatMap(summary -> persistCleanupResult(name, summary, false))
                .then(Mono.defer(() -> itemProcessor.adoptAndVerify(job, name, chosen)))
                .then();
        }
        var names = new LinkedHashSet<String>();
        matching.forEach(att -> {
            var attName = attachmentName(att);
            if (Texts.isNotBlank(attName)) {
                names.add(attName);
            }
        });
        var status = item.getStatus();
        if (status != null && Texts.isNotBlank(status.getNewAttachmentName())) {
            names.add(status.getNewAttachmentName());
        }
        return cleanupAll(policy, names, sharedCache)
            .flatMap(summary -> persistCleanupResult(name, summary, true))
            .then(Mono.defer(() -> markInterrupted(name)))
            .then();
    }

    private Mono<Void> markInterrupted(String itemName) {
        return extensionOps.update(MigrationItem.class, itemName, current -> {
                var status = current.ensureStatus();
                if (JobStatusCalculator.isConcluded(status.getUploadState())) {
                    return;
                }
                status.setUploadState(UploadState.FAILED);
                status.setError(ErrorInfo.of(TransferItemProcessor.UPLOAD_FAILED,
                    UPLOAD_INTERRUPTED_MESSAGE));
                status.setVerifyStatus(null);
                status.setVerifyError(null);
            }, ModelValidator::requireItem)
            .then();
    }

    private Mono<CleanupSummary> cleanupAll(String policy, Collection<String> names,
        AttachmentCleanupService.SharedObjectCache sharedCache) {
        var targets = names.stream()
            .filter(Texts::isNotBlank)
            .distinct()
            .toList();
        if (targets.isEmpty()) {
            return Mono.just(CleanupSummary.EMPTY);
        }
        return Flux.fromIterable(targets)
            .concatMap(attName -> cleanupService.cleanupNewAttachmentChecked(policy, attName,
                    sharedCache)
                .onErrorResume(error -> Mono.just(new AttachmentCleanupService.CleanupResult(
                    TargetCleanupState.FAILED,
                    "cleanup_failed: " + ErrorClassification.safeReason(error)))))
            .collectList()
            .map(CleanupSummary::from);
    }

    private Mono<Void> persistCleanupResult(String itemName, CleanupSummary summary,
        boolean includeCleaned) {
        if (summary.state() == null) {
            return Mono.empty();
        }
        if (!includeCleaned && summary.state() == TargetCleanupState.CLEANED) {
            return Mono.empty();
        }
        return extensionOps.update(MigrationItem.class, itemName, current -> {
                var status = current.ensureStatus();
                status.setTargetCleanupState(summary.state());
                status.setTargetCleanupError(summary.error());
            }, ModelValidator::requireItem)
            .then();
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

    private static boolean belongsToTargetPolicy(Attachment attachment, String targetPolicy) {
        if (Texts.isBlank(targetPolicy)) {
            return true;
        }
        return attachment.getSpec() != null
            && targetPolicy.equals(attachment.getSpec().getPolicyName());
    }

    private static Comparator<Attachment> candidateOrder(MigrationItem item) {
        var preferred = item.getStatus() == null
            ? null : item.getStatus().getNewAttachmentName();
        return Comparator
            .comparingInt((Attachment attachment) -> preferred != null
                && preferred.equals(attachmentName(attachment)) ? 0 : 1)
            .thenComparing(attachment -> {
                var name = attachmentName(attachment);
                return name == null ? "" : name;
            });
    }

    private void logFailure(MigrationItem item, String jobName, Throwable error) {
        log.warn("Failed to converge uncertain item {} of job {}: {}", itemName(item), jobName,
            ErrorClassification.safeReason(error));
    }

    private static String itemName(MigrationItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }

    private static String attachmentName(Attachment attachment) {
        return attachment == null || attachment.getMetadata() == null
            ? null : attachment.getMetadata().getName();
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
