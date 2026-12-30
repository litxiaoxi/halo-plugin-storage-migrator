package cn.litx.storagemigrator.rollback;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobStatusCalculator;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.RollbackWarning;
import cn.litx.storagemigrator.model.SourceCheck;
import cn.litx.storagemigrator.model.SourceCheckStatus;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.RollbackSourceCheckView;
import cn.litx.storagemigrator.web.dto.RollbackWarningsResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Old-attachment pre-rollback check (api.md §2.12, implementation §6.1 step 9).
 * Re-reads every TRANSFERRED item's old attachment and reports
 * {@code MISSING}/{@code CHANGED} warnings. The GET endpoint path is purely
 * read-only; rollback acceptance persists the same evaluation.
 */
@Service
@RequiredArgsConstructor
public class RollbackWarningService {

    static final String ACTION = "rollback-warnings";
    private static final int ITEM_CONCURRENCY = 8;
    static final List<String> ROLLBACK_PHASES = List.of(
        JobPhase.RUNNING.name(), JobPhase.PAUSED.name(),
        JobPhase.PARTIALLY_FAILED.name(), JobPhase.REWRITING.name(),
        JobPhase.AWAITING_CONFIRM.name());

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final AttachmentAccessor attachmentAccessor;

    /** Read-only warnings for {@code GET /jobs/{name}/rollback-warnings}. */
    public Mono<RollbackWarningsResult> preview(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> MigrationException.jobNotFound(jobName)))
            .flatMap(job -> {
                var phase = JobStatusCalculator.phaseOf(job);
                if (!JobStatusCalculator.allowsRollback(job)) {
                    return Mono.error(MigrationException.jobInvalidState(
                        phase == null ? null : phase.name(), ACTION, ROLLBACK_PHASES));
                }
                return extensionOps.listItems(jobName).flatMap(this::evaluate)
                    .map(RollbackEvaluation::result);
            });
    }

    /** Evaluates all TRANSFERRED items; does not write any extension. */
    public Mono<RollbackEvaluation> evaluate(List<MigrationItem> items) {
        return evaluate(items, null);
    }

    /**
     * Same evaluation with an optional callback invoked after each transferred
     * item is checked. Reads are bounded-parallel while result order stays
     * stable.
     */
    public Mono<RollbackEvaluation> evaluate(List<MigrationItem> items,
        Consumer<Integer> progress) {
        var now = Times.now();
        var transferred = new ArrayList<MigrationItem>();
        if (items != null) {
            for (var item : items) {
                if (JobStatusCalculator.stateOf(item) == UploadState.TRANSFERRED) {
                    transferred.add(item);
                }
            }
        }
        var done = new AtomicInteger();
        return Flux.fromIterable(transferred)
            .flatMapSequential(item -> checkItem(item, now)
                .doOnNext(checked -> {
                    int count = done.incrementAndGet();
                    if (progress != null) {
                        progress.accept(count);
                    }
                }), ITEM_CONCURRENCY)
            .collectList()
            .map(checked -> build(now, checked));
    }

    private Mono<CheckedItem> checkItem(MigrationItem item, Instant checkedAt) {
        var name = itemName(item);
        var spec = item.getSpec();
        var attachmentName = spec == null ? null : spec.getAttachmentName();
        return attachmentAccessor.find(attachmentName)
            .map(optional -> {
                SourceSnapshot snapshot = spec == null ? null : spec.getSourceSnapshot();
                SourceCheck check;
                if (snapshot == null) {
                    check = new SourceCheck(checkedAt, SourceCheckStatus.MISSING, List.of());
                } else {
                    check = AttachmentAccessor.checkSource(snapshot,
                        spec.getSourcePolicyName(), optional.orElse(null), checkedAt);
                }
                return new CheckedItem(name, attachmentName, check);
            })
            .defaultIfEmpty(new CheckedItem(name, attachmentName,
                new SourceCheck(checkedAt, SourceCheckStatus.MISSING, List.of())));
    }

    private RollbackEvaluation build(Instant checkedAt, List<CheckedItem> checked) {
        var checkedAtText = Times.format(checkedAt);
        var warnings = new ArrayList<RollbackWarning>();
        var sourceChecks = new ArrayList<RollbackSourceCheckView>();
        var checksByItem = new LinkedHashMap<String, SourceCheck>();
        for (var entry : checked) {
            var check = entry.check();
            var changedFields = check.getChangedFields() == null
                ? List.<String>of() : new ArrayList<>(check.getChangedFields());
            sourceChecks.add(new RollbackSourceCheckView(entry.itemName(),
                entry.attachmentName(), checkedAtText, check.getStatus(), changedFields));
            if (Texts.isNotBlank(entry.itemName())) {
                checksByItem.put(entry.itemName(), check);
            }
            if (check.getStatus() != SourceCheckStatus.OK) {
                warnings.add(new RollbackWarning(entry.itemName(), entry.attachmentName(),
                    check.getStatus(), changedFields));
            }
        }
        return new RollbackEvaluation(
            new RollbackWarningsResult(checkedAtText, warnings, sourceChecks), checksByItem);
    }

    private static String itemName(MigrationItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }

    record CheckedItem(String itemName, String attachmentName, SourceCheck check) {
    }

    public record RollbackEvaluation(RollbackWarningsResult result,
        Map<String, SourceCheck> checksByItem) {
    }
}
