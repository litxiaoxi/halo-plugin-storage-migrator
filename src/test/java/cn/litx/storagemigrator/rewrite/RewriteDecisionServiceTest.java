package cn.litx.storagemigrator.rewrite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobQueryService;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.JobDetail;
import cn.litx.storagemigrator.web.dto.RewriteDecisionRequest;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class RewriteDecisionServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private JobQueryService jobQueryService;
    private RewriteRunner rewriteRunner;
    private RewriteDecisionService service;
    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        jobQueryService = mock(JobQueryService.class);
        rewriteRunner = mock(RewriteRunner.class);
        service = new RewriteDecisionService(client, extensionOps, jobQueryService,
            rewriteRunner);
        when(client.fetch(eq(MigrationJob.class), eq("job-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(extensionOps.update(eq(MigrationJob.class), eq("job-1"), any(), any()))
            .thenAnswer(invocation -> {
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                mutation.accept(jobRef.get());
                return Mono.just(jobRef.get());
            });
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

    @Test
    void choosingRewriteEntersRewritingAndStartsRunner() {
        var job = job(JobPhase.AWAITING_REWRITE_DECISION);
        var request = new RewriteDecisionRequest();
        request.setRewriteReferences(true);

        service.decide("job-1", request, "alice").block();

        assertThat(job.getStatus().getRewriteReferences()).isTrue();
        assertThat(job.getStatus().getRewriteDecidedBy()).isEqualTo("alice");
        assertThat(job.getStatus().getRewriteDecidedAt()).isNotNull();
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.REWRITING);
        verify(rewriteRunner).start("job-1");
    }

    @Test
    void choosingNoRewriteEntersAwaitingConfirmWithoutRunner() {
        var job = job(JobPhase.AWAITING_REWRITE_DECISION);
        var request = new RewriteDecisionRequest();
        request.setRewriteReferences(false);

        service.decide("job-1", request, "alice").block();

        assertThat(job.getStatus().getRewriteReferences()).isFalse();
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
        verify(rewriteRunner, never()).start(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void requiresExplicitDecision() {
        job(JobPhase.AWAITING_REWRITE_DECISION);
        assertThatThrownBy(() -> service.decide("job-1", new RewriteDecisionRequest(), "alice")
            .block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(422);
                assertThat(migrationError.code()).isEqualTo("migration.job.dispositionRequired");
            });
        verify(rewriteRunner, never()).start(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void rejectsWhenPhaseIsNotAwaitingDecision() {
        job(JobPhase.RUNNING);
        var request = new RewriteDecisionRequest();
        request.setRewriteReferences(true);
        assertThatThrownBy(() -> service.decide("job-1", request, "alice").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(409);
                assertThat(migrationError.code()).isEqualTo("migration.job.invalidState");
                assertThat(migrationError.details())
                    .containsEntry("currentPhase", "RUNNING")
                    .containsEntry("action", "rewrite-decision");
            });
        verify(rewriteRunner, never()).start(org.mockito.ArgumentMatchers.anyString());
    }
}
