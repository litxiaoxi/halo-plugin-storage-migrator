package cn.litx.storagemigrator.rewrite;

import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobQueryService;
import cn.litx.storagemigrator.job.JobStatusCalculator;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Rewriting-stage control endpoints (implementation §5.3, api.md §3.4):
 * {@code POST /jobs/{name}/retry} (rewrite-item branch) and
 * {@code POST /jobs/{name}/rewrite-items/{rewriteItemName}/exclude}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RewriteControlService {

    private static final String ACTION_RETRY = "retry";
    private static final String ACTION_EXCLUDE = "exclude";
    private static final List<String> REWRITING_ONLY = List.of(JobPhase.REWRITING.name());

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final JobQueryService jobQueryService;
    private final RewriteRunner rewriteRunner;

    /**
     * Retries one failed rewrite item or (when {@code rewriteItemName} is
     * null) every failed rewrite item of a job in {@code REWRITING}.
     */
    public Mono<JobDetail> retry(String jobName, String rewriteItemName, String operator) {
        var targetName = Texts.trimToNull(rewriteItemName);
        return fetchJob(jobName).flatMap(job -> {
            var phase = JobStatusCalculator.phaseOf(job);
            if (phase != JobPhase.REWRITING) {
                return Mono.error(invalidState(phase, ACTION_RETRY));
            }
            return extensionOps.listRewriteItems(jobName).flatMap(items -> {
                var targets = new ArrayList<RewriteItem>();
                if (targetName != null) {
                    var target = items.stream()
                        .filter(item -> targetName.equals(itemName(item)))
                        .findFirst();
                    if (target.isEmpty()) {
                        return Mono.error(MigrationException.rewriteItemNotFound(jobName,
                            targetName));
                    }
                    if (JobStatusCalculator.rewriteStateOf(target.get())
                        != RewriteItemState.FAILED) {
                        return Mono.error(invalidState(phase, ACTION_RETRY));
                    }
                    targets.add(target.get());
                } else {
                    for (var item : items) {
                        if (JobStatusCalculator.rewriteStateOf(item) == RewriteItemState.FAILED) {
                            targets.add(item);
                        }
                    }
                    if (targets.isEmpty()) {
                        return Mono.error(invalidState(phase, ACTION_RETRY));
                    }
                }
                var by = Texts.defaultIfBlank(operator, "system");
                for (var target : targets) {
                    log.info("Job {} rewrite item {} retry requested by {}", jobName,
                        itemName(target), by);
                }
                return Flux.fromIterable(targets)
                    .concatMap(item -> resetForRetry(jobName, item, phase))
                    .then(Mono.defer(() -> rewriteRunner.refreshAndEvaluate(jobName)))
                    .then(Mono.defer(() -> {
                        rewriteRunner.start(jobName);
                        return jobQueryService.detail(jobName, false);
                    }));
            });
        });
    }

    private Mono<Void> resetForRetry(String jobName, RewriteItem snapshot, JobPhase phase) {
        var name = itemName(snapshot);
        if (Texts.isBlank(name)) {
            return Mono.error(MigrationException.rewriteItemNotFound(jobName, name));
        }
        var applied = new AtomicBoolean(false);
        return extensionOps.update(RewriteItem.class, name, current -> {
                applied.set(false);
                if (current.getSpec() == null
                    || !jobName.equals(current.getSpec().getJobName())) {
                    return;
                }
                if (JobStatusCalculator.rewriteStateOf(current) != RewriteItemState.FAILED) {
                    return;
                }
                var status = current.ensureStatus();
                status.setState(RewriteItemState.PENDING);
                status.setFields(null);
                status.setReplacedCount(0);
                status.setConflict(null);
                status.setRecordVersion(null);
                status.setError(null);
                applied.set(true);
            }, ModelValidator::requireRewriteItem)
            .flatMap(updated -> {
                if (!applied.get()) {
                    return Mono.error(invalidState(phase, ACTION_RETRY));
                }
                return Mono.empty();
            });
    }

    /** Excludes a failed rewrite item during {@code REWRITING}. */
    public Mono<JobDetail> exclude(String jobName, String rewriteItemName, String operator) {
        var targetName = Texts.trimToNull(rewriteItemName);
        if (targetName == null) {
            return Mono.error(MigrationException.requestInvalid("rewriteItemName", "required"));
        }
        return fetchJob(jobName).flatMap(job -> {
            var phase = JobStatusCalculator.phaseOf(job);
            if (phase != JobPhase.REWRITING) {
                return Mono.error(invalidState(phase, ACTION_EXCLUDE));
            }
            return client.fetch(RewriteItem.class, targetName)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(optional -> {
                    if (optional.isEmpty() || optional.get().getSpec() == null
                        || !jobName.equals(optional.get().getSpec().getJobName())) {
                        return Mono.error(MigrationException.rewriteItemNotFound(jobName,
                            targetName));
                    }
                    var applied = new AtomicBoolean(false);
                    return extensionOps.update(RewriteItem.class, targetName, current -> {
                            applied.set(false);
                            if (current.getSpec() == null
                                || !jobName.equals(current.getSpec().getJobName())) {
                                return;
                            }
                            if (JobStatusCalculator.rewriteStateOf(current)
                                != RewriteItemState.FAILED) {
                                return;
                            }
                            var status = current.ensureStatus();
                            status.setState(RewriteItemState.EXCLUDED);
                            status.setConflict(null);
                            status.setError(null);
                            applied.set(true);
                        }, ModelValidator::requireRewriteItem)
                        .flatMap(updated -> {
                            if (!applied.get()) {
                                return Mono.error(invalidState(phase, ACTION_EXCLUDE));
                            }
                            log.info("Job {} rewrite item {} excluded by {}", jobName,
                                targetName, Texts.defaultIfBlank(operator, "system"));
                            return rewriteRunner.refreshAndEvaluate(jobName)
                                .then(jobQueryService.detail(jobName, false));
                        });
                });
        });
    }

    private Mono<MigrationJob> fetchJob(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)));
    }

    private static MigrationException invalidState(JobPhase phase, String action) {
        return MigrationException.jobInvalidState(phase == null ? null : phase.name(), action,
            REWRITING_ONLY);
    }

    private static String itemName(RewriteItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }
}
