package cn.litx.storagemigrator.rewrite;

import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobQueryService;
import cn.litx.storagemigrator.job.JobStatusCalculator;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.JobDetail;
import cn.litx.storagemigrator.web.dto.RewriteDecisionRequest;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Post-transfer rewrite decision ({@code POST /jobs/{name}/rewrite-decision}):
 * once every attachment item is concluded and at least one is transferred, the
 * job waits in {@code AWAITING_REWRITE_DECISION} until the operator explicitly
 * chooses to rewrite old link references ({@code REWRITING}) or not
 * ({@code AWAITING_CONFIRM}).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RewriteDecisionService {

    static final List<String> DECISION_PHASES =
        List.of(JobPhase.AWAITING_REWRITE_DECISION.name());
    private static final List<String> DECISION_VALUES = List.of("true", "false");

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final JobQueryService jobQueryService;
    private final RewriteRunner rewriteRunner;

    public Mono<JobDetail> decide(String jobName, RewriteDecisionRequest request,
        String operator) {
        var value = request == null ? null : request.getRewriteReferences();
        if (value == null) {
            return Mono.error(MigrationException.dispositionRequired(
                "rewriteReferences", DECISION_VALUES));
        }
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (phase != JobPhase.AWAITING_REWRITE_DECISION) {
                    return Mono.error(invalidState(phase));
                }
                var applied = new AtomicBoolean(false);
                var by = Texts.defaultIfBlank(operator, "system");
                var now = Times.now();
                return extensionOps.update(MigrationJob.class, jobName, current -> {
                        applied.set(false);
                        var status = current.ensureStatus();
                        if (status.getPhase() != JobPhase.AWAITING_REWRITE_DECISION) {
                            return;
                        }
                        status.setRewriteReferences(value);
                        status.setRewriteDecidedBy(by);
                        status.setRewriteDecidedAt(now);
                        status.setPauseRequested(false);
                        status.setLastProgressAt(now);
                        status.setPhase(value ? JobPhase.REWRITING : JobPhase.AWAITING_CONFIRM);
                        applied.set(true);
                    }, ModelValidator::requireJob)
                    .flatMap(updated -> {
                        if (!applied.get()) {
                            return client.fetch(MigrationJob.class, jobName)
                                .map(JobStatusCalculator::phaseOf)
                                .defaultIfEmpty(JobPhase.AWAITING_CONFIRM)
                                .flatMap(latest -> Mono.<JobDetail>error(invalidState(latest)));
                        }
                        log.info("Job {} rewrite decision {} by {}", jobName, value, by);
                        if (value) {
                            rewriteRunner.start(jobName);
                        }
                        return jobQueryService.detail(jobName, false);
                    });
            });
    }

    private static MigrationException invalidState(JobPhase phase) {
        return MigrationException.jobInvalidState(phase == null ? null : phase.name(),
            "rewrite-decision", DECISION_PHASES);
    }
}
