package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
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
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Best-effort cleanup of residual new attachments belonging to
 * {@code FAILED}/{@code ABANDONED} items (implementation §4.4/§6.1 step 3).
 * Used by rollback; mirrors the cancellation residual cleanup logic.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ResidualCleanupService {

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final AttachmentCleanupService cleanupService;
    private final AttachmentAccessor attachmentAccessor;

    public Mono<Void> cleanupFailedResiduals(String jobName) {
        return Mono.defer(() -> client.fetch(MigrationJob.class, jobName)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty()))
            .flatMap(jobOpt -> extensionOps.listItems(jobName).flatMap(items -> {
                var failedLike = items.stream()
                    .filter(item -> {
                        var state = JobStatusCalculator.stateOf(item);
                        return state == UploadState.FAILED || state == UploadState.ABANDONED;
                    })
                    .toList();
                if (failedLike.isEmpty()) {
                    return Mono.<Void>empty();
                }
                var jobTargetPolicy = jobOpt.map(job -> job.getSpec() == null
                    ? null : job.getSpec().getTargetPolicyName()).orElse(null);
                var protectedNames = new LinkedHashSet<String>();
                for (var item : items) {
                    var status = item.getStatus();
                    if (JobStatusCalculator.stateOf(item) == UploadState.TRANSFERRED
                        && status != null && Texts.isNotBlank(status.getNewAttachmentName())) {
                        protectedNames.add(status.getNewAttachmentName());
                    }
                }
                return attachmentAccessor.listByPolicy(jobTargetPolicy)
                    .collectList()
                    .flatMap(attachments -> {
                        var residues = indexResidues(jobName, attachments, protectedNames);
                        var sharedCache = cleanupService.newSharedObjectCache();
                        return Flux.fromIterable(failedLike)
                            .concatMap(item -> cleanupResidualItem(item, jobTargetPolicy,
                                    residues.getOrDefault(sourceAttachmentName(item), List.of()),
                                    sharedCache)
                                .onErrorResume(error -> {
                                    log.warn("Residual cleanup failed for job {} item {}: {}",
                                        jobName, itemName(item),
                                        ErrorClassification.safeReason(error));
                                    return Mono.empty();
                                }))
                            .then();
                    });
            }))
            .then();
    }

    private Map<String, List<Attachment>> indexResidues(String jobName,
        List<Attachment> attachments, Set<String> protectedNames) {
        var index = new LinkedHashMap<String, List<Attachment>>();
        for (var attachment : attachments) {
            var name = attachmentName(attachment);
            if (Texts.isBlank(name) || protectedNames.contains(name)) {
                continue;
            }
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

    private Mono<Void> cleanupResidualItem(MigrationItem snapshot, String jobTargetPolicy,
        List<Attachment> scannedCandidates,
        AttachmentCleanupService.SharedObjectCache sharedCache) {
        var name = itemName(snapshot);
        if (Texts.isBlank(name)) {
            return Mono.empty();
        }
        var spec = snapshot.getSpec();
        var policy = spec != null && Texts.isNotBlank(spec.getTargetPolicyName())
            ? spec.getTargetPolicyName() : jobTargetPolicy;
        var status = snapshot.getStatus();
        var recordedName = status == null ? null : status.getNewAttachmentName();
        var names = new LinkedHashSet<String>();
        var scannedNames = new ArrayList<String>();
        for (var candidate : scannedCandidates) {
            var candidateName = attachmentName(candidate);
            if (Texts.isNotBlank(candidateName)) {
                scannedNames.add(candidateName);
                names.add(candidateName);
            }
        }
        if (Texts.isNotBlank(recordedName)) {
            names.add(recordedName);
        }
        if (names.isEmpty()) {
            return Mono.empty();
        }
        var currentState = status == null ? null : status.getTargetCleanupState();
        if (names.size() == 1 && Texts.isNotBlank(recordedName)
            && names.contains(recordedName)
            && (currentState == TargetCleanupState.CLEANED
                || currentState == TargetCleanupState.RETAINED_SHARED_OBJECT)) {
            return Mono.empty();
        }
        var nameToRecord = Texts.isNotBlank(recordedName) ? recordedName
            : (scannedNames.isEmpty() ? null : scannedNames.get(0));
        return Flux.fromIterable(names)
            .concatMap(attName -> cleanupService.cleanupNewAttachmentChecked(policy, attName,
                    sharedCache)
                .onErrorResume(error -> Mono.just(new AttachmentCleanupService.CleanupResult(
                    TargetCleanupState.FAILED,
                    "cleanup_failed: " + ErrorClassification.safeReason(error)))))
            .collectList()
            .flatMap(results -> {
                var summary = aggregate(results);
                return extensionOps.update(MigrationItem.class, name, current -> {
                        var itemStatus = current.ensureStatus();
                        var state = itemStatus.getUploadState();
                        if (state != UploadState.FAILED && state != UploadState.ABANDONED) {
                            return;
                        }
                        if (Texts.isBlank(itemStatus.getNewAttachmentName())
                            && Texts.isNotBlank(nameToRecord)) {
                            itemStatus.setNewAttachmentName(nameToRecord);
                        }
                        if (summary.state() != null) {
                            itemStatus.setTargetCleanupState(summary.state());
                            itemStatus.setTargetCleanupError(summary.error());
                        }
                    }, ModelValidator::requireItem)
                    .then();
            });
    }

    private static CleanupSummary aggregate(
        List<AttachmentCleanupService.CleanupResult> results) {
        if (results == null || results.isEmpty()) {
            return new CleanupSummary(null, null);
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
        return new CleanupSummary(null, null);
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
    }
}
