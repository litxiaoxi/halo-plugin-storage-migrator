package cn.litx.storagemigrator.rewrite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.MigrationLockService;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.RewriteMappingEntry;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rollback.RollbackRunner;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.scan.RecordScanner;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class RewriteRunnerTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private RecordScanner recordScanner;
    private RewriteMappingBuilder mappingBuilder;
    private RewriteItemProcessor itemProcessor;
    private RewriteCoordinator coordinator;
    private MigrationLockService lockService;
    private AttachmentUrlService urlService;
    private RollbackRunner rollbackRunner;
    private RewriteRunner runner;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();
    private final List<RewriteItem> rewriteItems = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        recordScanner = mock(RecordScanner.class);
        mappingBuilder = mock(RewriteMappingBuilder.class);
        itemProcessor = mock(RewriteItemProcessor.class);
        coordinator = new RewriteCoordinator();
        lockService = mock(MigrationLockService.class);
        urlService = mock(AttachmentUrlService.class);
        when(urlService.siteOrigin()).thenReturn(Optional.empty());
        rollbackRunner = mock(RollbackRunner.class);
        when(rollbackRunner.kick(anyString())).thenReturn(Mono.empty());
        runner = new RewriteRunner(client, extensionOps, recordScanner, mappingBuilder,
            itemProcessor, coordinator, lockService, urlService, rollbackRunner,
            new cn.litx.storagemigrator.job.BackgroundTaskRegistry());

        when(client.fetch(eq(MigrationJob.class), eq("job-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(extensionOps.listItems("job-1")).thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
        when(extensionOps.listRewriteItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(rewriteItems)));
        when(extensionOps.update(eq(MigrationJob.class), eq("job-1"), any(), any()))
            .thenAnswer(invocation -> {
                var job = jobRef.get();
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                mutation.accept(job);
                return Mono.just(job);
            });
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
        when(client.create(any(RewriteItem.class))).thenAnswer(invocation -> {
            RewriteItem item = invocation.getArgument(0);
            rewriteItems.add(item);
            return Mono.just(item);
        });
        when(lockService.releaseBestEffort(anyString(), any(LockPurpose.class)))
            .thenReturn(Mono.empty());
        when(recordScanner.scan(any())).thenReturn(Flux.empty());
    }

    private MigrationJob job(JobPhase phase) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setAttachmentNames(List.of("old-1"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(true);
        spec.setOptions(options);
        spec.setCreatedBy("admin");
        var status = job.ensureStatus();
        status.setPhase(phase);
        status.setRewriteItemCount(0);
        status.setRewrittenCount(0);
        status.setFailedRewriteItemCount(0);
        jobRef.set(job);
        return job;
    }

    private static MigrationItem transferredItem() {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName("item-1");
        item.setMetadata(metadata);
        item.ensureSpec().setAttachmentName("old-1");
        var status = item.ensureStatus();
        status.setUploadState(UploadState.TRANSFERRED);
        return item;
    }

    private static RewriteItem rewriteItem(String name, RewriteItemState state) {
        var item = new RewriteItem();
        var metadata = new Metadata();
        metadata.setName(name);
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setGroup("content.halo.run");
        spec.setVersion("v1alpha1");
        spec.setKind("Post");
        spec.setName("post-1");
        spec.setAffectedAttachmentNames(List.of("old-1"));
        var status = item.ensureStatus();
        status.setState(state);
        status.setReplacedCount(0);
        return item;
    }

    @Test
    void mappingConflictDelegatesToRollbackWithError() {
        job(JobPhase.REWRITING);
        items.add(transferredItem());
        when(mappingBuilder.build(any())).thenReturn(Mono.just(
            new RewriteMappingBuilder.MappingResult(List.of(),
                List.of(new RewriteMappingBuilder.MappingConflict("https://old",
                    List.of("old-1", "old-2"))))));

        runner.processJob("job-1").block();

        var job = jobRef.get();
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.ROLLING_BACK);
        assertThat(job.getStatus().getError().getCode())
            .isEqualTo(RewriteRunner.ERROR_MAPPING_CONFLICT);
        assertThat(job.getStatus().getRewriteMapping()).isNull();
        verify(recordScanner, never()).scan(any());
        verify(itemProcessor, never()).process(anyString(), any(), any());
        verify(rollbackRunner).kick("job-1");
    }

    @Test
    void mappingConflictWithoutTransferredItemsAlsoDelegatesToRollback() {
        job(JobPhase.REWRITING);
        when(mappingBuilder.build(any())).thenReturn(Mono.just(
            new RewriteMappingBuilder.MappingResult(List.of(),
                List.of(new RewriteMappingBuilder.MappingConflict("https://old",
                    List.of("old-1", "old-2"))))));

        runner.processJob("job-1").block();

        var job = jobRef.get();
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.ROLLING_BACK);
        assertThat(job.getStatus().getError().getCode())
            .isEqualTo(RewriteRunner.ERROR_MAPPING_CONFLICT);
        verify(rollbackRunner).kick("job-1");
        verify(lockService, never()).releaseBestEffort(anyString(), any());
    }

    @Test
    void freezesMappingCreatesItemsRewritesAndEntersAwaitingConfirm() {
        job(JobPhase.REWRITING);
        items.add(transferredItem());
        var entries = List.of(new RewriteMappingEntry(
            "https://old.example.com/a.jpg", "https://new.example.com/b.jpg", "old-1"));
        when(mappingBuilder.build(any()))
            .thenReturn(Mono.just(new RewriteMappingBuilder.MappingResult(entries, List.of())));
        var hit = new cn.litx.storagemigrator.scan.ScannedRecord(
            new cn.litx.storagemigrator.model.RecordRef("content.halo.run", "v1alpha1", "Post",
                "post-1"),
            "Title", "/archives/p", List.of(new cn.litx.storagemigrator.scan.FieldHit(
                "/spec/cover", List.of("old-1"), 1)), 1);
        when(recordScanner.scan(any())).thenReturn(Flux.just(
            cn.litx.storagemigrator.scan.ScanOutcome.hit(hit)));
        when(itemProcessor.process(anyString(), any(RewriteItem.class), any()))
            .thenAnswer(invocation -> {
                RewriteItem item = invocation.getArgument(1);
                var stored = rewriteItems.stream()
                    .filter(candidate -> candidate.getMetadata().getName()
                        .equals(item.getMetadata().getName()))
                    .findFirst().orElseThrow();
                stored.getStatus().setState(RewriteItemState.REWRITTEN);
                stored.getStatus().setReplacedCount(1);
                return Mono.just(stored);
            });

        runner.processJob("job-1").block();

        var job = jobRef.get();
        assertThat(job.getStatus().getRewriteMapping()).hasSize(1);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
        assertThat(job.getStatus().getRewriteItemCount()).isEqualTo(1);
        assertThat(job.getStatus().getRewrittenCount()).isEqualTo(1);
        assertThat(job.getStatus().getFailedRewriteItemCount()).isZero();
        assertThat(rewriteItems).hasSize(1);
        assertThat(rewriteItems.get(0).getSpec().getName()).isEqualTo("post-1");
        assertThat(rewriteItems.get(0).getSpec().getDisplayLabel()).isEqualTo("Title");
        assertThat(rewriteItems.get(0).getSpec().getAffectedAttachmentNames())
            .containsExactly("old-1");
    }

    @Test
    void failedRewriteItemKeepsJobInRewritingAndCountsFailure() {
        job(JobPhase.REWRITING);
        var job = jobRef.get();
        job.getStatus().setRewriteMapping(List.of(new RewriteMappingEntry(
            "https://old/a.jpg", "https://new/b.jpg", "old-1")));
        rewriteItems.add(rewriteItem("rw-1", RewriteItemState.FAILED));

        runner.processJob("job-1").block();

        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.REWRITING);
        assertThat(jobRef.get().getStatus().getFailedRewriteItemCount()).isEqualTo(1);
        assertThat(jobRef.get().getStatus().getRewrittenCount()).isZero();
        verify(itemProcessor, never()).process(anyString(), any(), any());
    }

    @Test
    void recordScanErrorCreatesFailedRewriteItemForOperatorRetry() {
        job(JobPhase.REWRITING);
        items.add(transferredItem());
        var entries = List.of(new RewriteMappingEntry(
            "https://old.example.com/a.jpg", "https://new.example.com/b.jpg", "old-1"));
        when(mappingBuilder.build(any()))
            .thenReturn(Mono.just(new RewriteMappingBuilder.MappingResult(entries, List.of())));
        var hit = new cn.litx.storagemigrator.scan.ScannedRecord(
            new cn.litx.storagemigrator.model.RecordRef("content.halo.run", "v1alpha1", "Post",
                "post-1"),
            "Title", null, List.of(new cn.litx.storagemigrator.scan.FieldHit(
                "/spec/cover", List.of("old-1"), 1)), 1);
        var error = cn.litx.storagemigrator.scan.ScanOutcome.error(
            new cn.litx.storagemigrator.model.RecordRef("content.halo.run", "v1alpha1", "Post",
                "post-2"), "read_failed");
        when(recordScanner.scan(any())).thenReturn(Flux.just(
            cn.litx.storagemigrator.scan.ScanOutcome.hit(hit), error));
        when(recordScanner.scanOne(any(), any())).thenReturn(Mono.just(error));
        when(itemProcessor.process(anyString(), any(RewriteItem.class), any()))
            .thenAnswer(invocation -> {
                RewriteItem item = invocation.getArgument(1);
                var stored = rewriteItems.stream()
                    .filter(candidate -> candidate.getMetadata().getName()
                        .equals(item.getMetadata().getName()))
                    .findFirst().orElseThrow();
                stored.getStatus().setState(RewriteItemState.REWRITTEN);
                stored.getStatus().setReplacedCount(1);
                return Mono.just(stored);
            });

        runner.processJob("job-1").block();

        var job = jobRef.get();
        assertThat(job.getStatus().getRewriteMapping()).hasSize(1);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.REWRITING);
        assertThat(rewriteItems).hasSize(2);
        var failed = rewriteItems.stream()
            .filter(item -> "post-2".equals(item.getSpec().getName()))
            .findFirst().orElseThrow();
        assertThat(failed.getStatus().getState()).isEqualTo(RewriteItemState.FAILED);
        assertThat(failed.getStatus().getError().getCode())
            .isEqualTo(RewriteRunner.ERROR_SCAN_READ_FAILED);
        verify(recordScanner, times(1)).scan(any());
        verify(recordScanner, times(2)).scanOne(eq(error.record()), any());
        verify(itemProcessor, times(1)).process(anyString(), any(), any());
    }

    @Test
    void wholeModelScanErrorBlocksMappingFreezeAndRecordsJobError() {
        job(JobPhase.REWRITING);
        items.add(transferredItem());
        // Apply job mutations lazily on subscription so an aborted chain does
        // not run later updates at assembly time.
        when(extensionOps.update(eq(MigrationJob.class), eq("job-1"), any(), any()))
            .thenAnswer(invocation -> {
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                return Mono.defer(() -> {
                    var current = jobRef.get();
                    mutation.accept(current);
                    return Mono.just(current);
                });
            });
        var entries = List.of(new RewriteMappingEntry(
            "https://old.example.com/a.jpg", "https://new.example.com/b.jpg", "old-1"));
        when(mappingBuilder.build(any()))
            .thenReturn(Mono.just(new RewriteMappingBuilder.MappingResult(entries, List.of())));
        when(recordScanner.scan(any())).thenReturn(Flux.just(
            cn.litx.storagemigrator.scan.ScanOutcome.error(
                new cn.litx.storagemigrator.model.RecordRef("content.halo.run", "v1alpha1", "Post",
                    "*"), "list_failed")));

        assertThatThrownBy(() -> runner.processJob("job-1").block())
            .isInstanceOf(RewriteRunner.RewriteScanException.class);

        var job = jobRef.get();
        assertThat(job.getStatus().getRewriteMapping()).isNull();
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.REWRITING);
        assertThat(job.getStatus().getError().getCode())
            .isEqualTo(RewriteRunner.ERROR_SCAN_FAILED);
        assertThat(rewriteItems).isEmpty();
        verify(recordScanner, times(1)).scan(any());
        verify(recordScanner, never()).scanOne(any(), any());
        verify(itemProcessor, never()).process(anyString(), any(), any());
    }

    @Test
    void unexpectedProcessErrorMarksItemFailedSoOperatorCanAct() {
        job(JobPhase.REWRITING);
        var job = jobRef.get();
        job.getStatus().setRewriteMapping(List.of(new RewriteMappingEntry(
            "https://old/a.jpg", "https://new/b.jpg", "old-1")));
        var item = rewriteItem("rw-1", RewriteItemState.PENDING);
        rewriteItems.add(item);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        when(itemProcessor.process(anyString(), any(RewriteItem.class), any()))
            .thenReturn(Mono.defer(() -> {
                attempts.incrementAndGet();
                return Mono.error(new IllegalStateException("read failed"));
            }));
        when(itemProcessor.failAfterError(eq("rw-1"), any()))
            .thenAnswer(invocation -> {
                item.getStatus().setState(RewriteItemState.FAILED);
                item.getStatus().setError(cn.litx.storagemigrator.model.ErrorInfo.of(
                    "REWRITE_FAILED", "改写过程异常"));
                return Mono.just(item);
            });

        runner.processJob("job-1").block();

        assertThat(attempts).hasValue(3);
        assertThat(item.getStatus().getState()).isEqualTo(RewriteItemState.FAILED);
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.REWRITING);
        assertThat(jobRef.get().getStatus().getFailedRewriteItemCount()).isEqualTo(1);
        verify(itemProcessor).failAfterError(eq("rw-1"), any());
    }

    @Test
    void stopRequestedErrorLeavesItemStateUntouchedForRollbackConvergence() {
        job(JobPhase.REWRITING);
        var job = jobRef.get();
        job.getStatus().setRewriteMapping(List.of(new RewriteMappingEntry(
            "https://old/a.jpg", "https://new/b.jpg", "old-1")));
        var item = rewriteItem("rw-1", RewriteItemState.WRITING);
        rewriteItems.add(item);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        when(itemProcessor.process(anyString(), any(RewriteItem.class), any()))
            .thenReturn(Mono.defer(() -> {
                attempts.incrementAndGet();
                coordinator.requestStop("job-1");
                return Mono.error(new IllegalStateException("interrupted"));
            }));

        runner.processJob("job-1").block();

        assertThat(attempts).hasValue(1);
        verify(itemProcessor, never()).failAfterError(anyString(), any());
        assertThat(coordinator.inFlightCount("job-1")).isZero();
        assertThat(item.getStatus().getState()).isEqualTo(RewriteItemState.WRITING);
    }

    @Test
    void existingItemsAreNotDuplicatedOnReinitialization() {
        job(JobPhase.REWRITING);
        var entries = List.of(new RewriteMappingEntry(
            "https://old.example.com/a.jpg", "https://new.example.com/b.jpg", "old-1"));
        when(mappingBuilder.build(any()))
            .thenReturn(Mono.just(new RewriteMappingBuilder.MappingResult(entries, List.of())));
        var existing = rewriteItem("rw-existing", RewriteItemState.REWRITTEN);
        existing.getSpec().setName("post-1");
        rewriteItems.add(existing);
        var hit = new cn.litx.storagemigrator.scan.ScannedRecord(
            new cn.litx.storagemigrator.model.RecordRef("content.halo.run", "v1alpha1", "Post",
                "post-1"),
            "Title", null, List.of(new cn.litx.storagemigrator.scan.FieldHit(
                "/spec/cover", List.of("old-1"), 1)), 1);
        when(recordScanner.scan(any())).thenReturn(Flux.just(
            cn.litx.storagemigrator.scan.ScanOutcome.hit(hit)));

        runner.processJob("job-1").block();

        assertThat(rewriteItems).hasSize(1);
        assertThat(jobRef.get().getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
    }
}
