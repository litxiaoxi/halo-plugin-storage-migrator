package cn.litx.storagemigrator.rewrite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobQueryService;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class RewriteControlServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private JobQueryService jobQueryService;
    private RewriteRunner rewriteRunner;
    private RewriteControlService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<RewriteItem> rewriteItems = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        jobQueryService = mock(JobQueryService.class);
        rewriteRunner = mock(RewriteRunner.class);
        service = new RewriteControlService(client, extensionOps, jobQueryService, rewriteRunner);

        when(client.fetch(eq(MigrationJob.class), eq("job-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(client.fetch(eq(MigrationJob.class), eq("missing"))).thenReturn(Mono.empty());
        when(client.fetch(eq(RewriteItem.class), anyString()))
            .thenAnswer(invocation -> {
                var name = (String) invocation.getArgument(1);
                return Mono.justOrEmpty(rewriteItems.stream()
                    .filter(item -> name.equals(item.getMetadata().getName()))
                    .findFirst().orElse(null));
            });
        when(extensionOps.listRewriteItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(rewriteItems)));
        when(extensionOps.update(eq(RewriteItem.class), anyString(), any(), any()))
            .thenAnswer(invocation -> {
                var name = (String) invocation.getArgument(1);
                var item = rewriteItems.stream()
                    .filter(candidate -> name.equals(candidate.getMetadata().getName()))
                    .findFirst().orElseThrow();
                Consumer<RewriteItem> mutation = invocation.getArgument(2);
                mutation.accept(item);
                return Mono.just(item);
            });
        when(rewriteRunner.refreshAndEvaluate("job-1")).thenReturn(Mono.empty());
        when(jobQueryService.detail("job-1", false)).thenReturn(Mono.just(new JobDetail()));
    }

    private MigrationJob job(JobPhase phase) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        job.ensureSpec();
        job.ensureStatus().setPhase(phase);
        jobRef.set(job);
        return job;
    }

    private RewriteItem item(String name, RewriteItemState state) {
        var item = new RewriteItem();
        var metadata = new Metadata();
        metadata.setName(name);
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setGroup("");
        spec.setVersion("v1alpha1");
        spec.setKind("ConfigMap");
        spec.setName("config-" + name);
        spec.setAffectedAttachmentNames(List.of("old-1"));
        var status = item.ensureStatus();
        status.setState(state);
        status.setReplacedCount(2);
        rewriteItems.add(item);
        return item;
    }

    @Test
    void retrySingleFailedRewriteItemResetsToPendingAndStartsRunner() {
        job(JobPhase.REWRITING);
        var failed = item("rw-1", RewriteItemState.FAILED);
        failed.getStatus().setError(
            new cn.litx.storagemigrator.model.ErrorInfo("X", "failed"));

        service.retry("job-1", "rw-1", "alice").block();

        assertThat(failed.getStatus().getState()).isEqualTo(RewriteItemState.PENDING);
        assertThat(failed.getStatus().getError()).isNull();
        assertThat(failed.getStatus().getFields()).isNull();
        assertThat(failed.getStatus().getReplacedCount()).isZero();
        verify(rewriteRunner).start("job-1");
    }

    @Test
    void retryWithoutTargetRetriesAllFailedRewriteItems() {
        job(JobPhase.REWRITING);
        var first = item("rw-1", RewriteItemState.FAILED);
        var second = item("rw-2", RewriteItemState.FAILED);
        item("rw-3", RewriteItemState.REWRITTEN);
        item("rw-4", RewriteItemState.PENDING);

        service.retry("job-1", null, "alice").block();

        assertThat(first.getStatus().getState()).isEqualTo(RewriteItemState.PENDING);
        assertThat(second.getStatus().getState()).isEqualTo(RewriteItemState.PENDING);
        assertThat(rewriteItems.get(3).getStatus().getState())
            .isEqualTo(RewriteItemState.PENDING);
        verify(rewriteRunner).start("job-1");
    }

    @Test
    void retryRejectsWrongPhaseMissingItemAndNonFailedState() {
        job(JobPhase.AWAITING_CONFIRM);
        assertCode(() -> service.retry("job-1", "rw-1", "alice").block(),
            "migration.job.invalidState");

        job(JobPhase.REWRITING);
        assertCode(() -> service.retry("job-1", "nope", "alice").block(),
            "migration.rewriteItem.notFound");

        item("rw-1", RewriteItemState.REWRITTEN);
        assertCode(() -> service.retry("job-1", "rw-1", "alice").block(),
            "migration.job.invalidState");

        // Omitting both targets with no failed rewrite items is rejected.
        assertCode(() -> service.retry("job-1", null, "alice").block(),
            "migration.job.invalidState");
        verify(rewriteRunner, never()).start(anyString());
    }

    @Test
    void retryMissingJobReturnsNotFound() {
        assertCode(() -> service.retry("missing", null, "alice").block(),
            "migration.job.notFound");
    }

    @Test
    void excludeMarksFailedItemExcludedAndEvaluatesGate() {
        job(JobPhase.REWRITING);
        var failed = item("rw-1", RewriteItemState.FAILED);
        failed.getStatus().setError(
            new cn.litx.storagemigrator.model.ErrorInfo("X", "failed"));

        service.exclude("job-1", "rw-1", "alice").block();

        assertThat(failed.getStatus().getState()).isEqualTo(RewriteItemState.EXCLUDED);
        assertThat(failed.getStatus().getError()).isNull();
        verify(rewriteRunner).refreshAndEvaluate("job-1");
    }

    @Test
    void excludeRejectsWrongPhaseMissingItemForeignItemAndNonFailedState() {
        job(JobPhase.AWAITING_CONFIRM);
        item("rw-1", RewriteItemState.FAILED);
        assertCode(() -> service.exclude("job-1", "rw-1", "alice").block(),
            "migration.job.invalidState");

        job(JobPhase.REWRITING);
        assertCode(() -> service.exclude("job-1", "nope", "alice").block(),
            "migration.rewriteItem.notFound");

        rewriteItems.get(0).getStatus().setState(RewriteItemState.REWRITTEN);
        assertCode(() -> service.exclude("job-1", "rw-1", "alice").block(),
            "migration.job.invalidState");

        var foreign = item("rw-foreign", RewriteItemState.FAILED);
        foreign.getSpec().setJobName("other-job");
        assertCode(() -> service.exclude("job-1", "rw-foreign", "alice").block(),
            "migration.rewriteItem.notFound");

        verify(rewriteRunner, never()).refreshAndEvaluate(anyString());
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable,
        String code) {
        assertThatThrownBy(callable)
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code()).isEqualTo(code));
    }
}
