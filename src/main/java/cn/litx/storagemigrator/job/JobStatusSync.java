package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Best-effort incremental updates of the persisted cleanup summaries during
 * long-running background passes so lightweight detail polling reflects
 * per-item progress before the pass concludes.
 */
@Slf4j
public final class JobStatusSync {

    private JobStatusSync() {
    }

    public static Mono<Void> applyOldCleanupTransition(ExtensionOps extensionOps, String jobName,
        OldAttachmentCleanupState from, OldAttachmentCleanupState to) {
        if (from == to) {
            return Mono.empty();
        }
        return update(extensionOps, jobName, status ->
            JobStatusCalculator.applyOldCleanupTransition(status, from, to));
    }

    public static Mono<Void> applyTargetCleanupTransition(ExtensionOps extensionOps,
        String jobName, UploadState uploadState, TargetCleanupState from,
        TargetCleanupState to) {
        if (from == to) {
            return Mono.empty();
        }
        return update(extensionOps, jobName, status ->
            JobStatusCalculator.applyTargetCleanupTransition(status, uploadState, from, to));
    }

    private static Mono<Void> update(ExtensionOps extensionOps, String jobName,
        Consumer<MigrationJob.Status> mutation) {
        if (Texts.isBlank(jobName)) {
            return Mono.empty();
        }
        return extensionOps.update(MigrationJob.class, jobName, current -> {
                var status = current.ensureStatus();
                mutation.accept(status);
                status.setLastProgressAt(Times.now());
            }, ModelValidator::requireJob)
            .then()
            .onErrorResume(error -> {
                log.warn("Failed to persist derived status of job {}: {}", jobName,
                    ErrorClassification.safeReason(error));
                return Mono.empty();
            });
    }
}
