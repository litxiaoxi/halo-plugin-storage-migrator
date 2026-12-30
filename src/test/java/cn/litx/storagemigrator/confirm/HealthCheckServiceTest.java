package cn.litx.storagemigrator.confirm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.http.LinkCheck;
import cn.litx.storagemigrator.http.Reachability;
import cn.litx.storagemigrator.http.SafeAttachmentHttpClient;
import cn.litx.storagemigrator.job.AttachmentCleanupService;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.model.HealthCheckCode;
import cn.litx.storagemigrator.model.HealthCheckResult;
import cn.litx.storagemigrator.model.HealthCheckWarningKind;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.model.RollbackWarning;
import cn.litx.storagemigrator.model.SourceCheck;
import cn.litx.storagemigrator.model.SourceCheckStatus;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.rollback.RollbackWarningService;
import cn.litx.storagemigrator.scan.FieldHit;
import cn.litx.storagemigrator.scan.ReferenceScanService;
import cn.litx.storagemigrator.scan.ScannedRecord;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.ExternalUrlSupport;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.HealthCheckProgressView;
import cn.litx.storagemigrator.web.dto.RollbackWarningsResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class HealthCheckServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private AttachmentAccessor attachmentAccessor;
    private AttachmentCleanupService cleanupService;
    private ExternalUrlSupport externalUrlSupport;
    private SafeAttachmentHttpClient httpClient;
    private ReferenceScanService referenceScanService;
    private RollbackWarningService warningService;
    private HealthCheckProgressService progressService;
    private HealthCheckService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();
    private final Map<String, Attachment> attachments = new LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        attachmentAccessor = mock(AttachmentAccessor.class);
        cleanupService = mock(AttachmentCleanupService.class);
        externalUrlSupport = mock(ExternalUrlSupport.class);
        httpClient = mock(SafeAttachmentHttpClient.class);
        referenceScanService = mock(ReferenceScanService.class);
        warningService = mock(RollbackWarningService.class);
        progressService = new HealthCheckProgressService();
        service = new HealthCheckService(client, extensionOps, attachmentAccessor,
            cleanupService, externalUrlSupport, httpClient, referenceScanService, warningService,
            progressService);

        when(client.fetch(eq(MigrationJob.class), anyString())).thenReturn(Mono.empty());
        when(client.fetch(eq(MigrationJob.class), eq("job-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(extensionOps.listItems("job-1"))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
        when(extensionOps.update(eq(MigrationJob.class), eq("job-1"), any(), any()))
            .thenAnswer(invocation -> {
                var job = jobRef.get();
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                mutation.accept(job);
                return Mono.just(job);
            });
        when(extensionOps.update(eq(MigrationItem.class), anyString(), any(), any()))
            .thenAnswer(invocation -> {
                var name = (String) invocation.getArgument(1);
                var item = items.stream()
                    .filter(candidate -> name.equals(candidate.getMetadata().getName()))
                    .findFirst().orElseThrow();
                Consumer<MigrationItem> mutation = invocation.getArgument(2);
                mutation.accept(item);
                return Mono.just(item);
            });
        when(attachmentAccessor.find(anyString()))
            .thenAnswer(invocation -> {
                var name = (String) invocation.getArgument(0);
                return Mono.just(Optional.ofNullable(attachments.get(name)));
            });
        when(externalUrlSupport.resolveAbsolute(anyString()))
            .thenAnswer(invocation -> Optional.of("http://localhost:3005" + invocation.getArgument(0)));
        when(httpClient.checkLink(anyString())).thenReturn(Mono.just(reachable("image/png", 100L)));
        when(referenceScanService.scanByName(any()))
            .thenReturn(Mono.just(ReferenceScanService.ScanResult.empty()));
        when(warningService.evaluate(any(), any()))
            .thenAnswer(invocation -> Mono.just(emptyEvaluation()));
        when(cleanupService.sharedStorageObject(anyString(), any(), any())).thenReturn(Mono.just(false));
        when(cleanupService.targetPolicyAvailable(anyString())).thenReturn(Mono.just(true));
    }

    private static LinkCheck reachable(String contentType, Long length) {
        return new LinkCheck(Reachability.REACHABLE, 200, null, contentType, length);
    }

    private static RollbackWarningService.RollbackEvaluation emptyEvaluation() {
        return new RollbackWarningService.RollbackEvaluation(
            new RollbackWarningsResult("2026-12-27T00:00:00Z", new ArrayList<>(),
                new ArrayList<>()),
            Map.of());
    }

    private MigrationJob job(JobPhase phase, boolean rewrite) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setAttachmentNames(List.of("old-1"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(rewrite);
        spec.setOptions(options);
        spec.setCreatedBy("admin");
        job.ensureStatus().setPhase(phase);
        jobRef.set(job);
        return job;
    }

    private MigrationItem item() {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName("item-1");
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName("old-1");
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        var snapshot = new SourceSnapshot();
        snapshot.setDisplayName("cover.png");
        snapshot.setMediaType("image/png");
        snapshot.setSize(100L);
        snapshot.setPermalink("/upload/old.png");
        snapshot.setThumbnails(Map.of("L", "/upload/old-l.png"));
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(UploadState.TRANSFERRED);
        status.setNewAttachmentName("new-1");
        status.setNewPermalink("/upload/new.png");
        status.setTargetCleanupState(cn.litx.storagemigrator.model.TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(cn.litx.storagemigrator.model.OldAttachmentCleanupState.KEPT);
        items.add(item);
        attachments.put("new-1", attachment("new-1", "target"));
        attachments.put("old-1", attachment("old-1", "source"));
        return item;
    }

    private static Attachment attachment(String name, String policy) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setPolicyName(policy);
        attachment.setSpec(spec);
        var status = new Attachment.AttachmentStatus();
        status.setPermalink("/upload/" + name + ".png");
        attachment.setStatus(status);
        return attachment;
    }

    @Test
    void healthCheckRequiresAwaitingConfirmAndExistingJob() {
        assertThatThrownBy(() -> service.healthCheck("missing").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).status().value())
                .isEqualTo(404));
        job(JobPhase.REWRITING, true);
        assertThatThrownBy(() -> service.healthCheck("job-1").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(409);
                assertThat(migrationError.code()).isEqualTo("migration.job.invalidState");
            });
    }

    @Test
    void healthyEvaluationPassesAndPersistsLastHealthCheckAndSourceChecks() {
        var job = job(JobPhase.AWAITING_CONFIRM, true);
        var item = item();
        var check = new SourceCheck(java.time.Instant.parse("2026-12-27T00:00:00Z"),
            SourceCheckStatus.OK, List.of());
        when(warningService.evaluate(any(), any())).thenReturn(Mono.just(
            new RollbackWarningService.RollbackEvaluation(
                new RollbackWarningsResult("2026-12-27T00:00:00Z", new ArrayList<>(),
                    new ArrayList<>()),
                Map.of("item-1", check))));

        var scanProgress = new AtomicReference<HealthCheckProgressView>();
        when(referenceScanService.scanByName(any())).thenAnswer(invocation -> {
            scanProgress.set(progressService.snapshot("job-1"));
            return Mono.just(ReferenceScanService.ScanResult.empty());
        });

        var result = service.healthCheck("job-1").block();

        assertThat(scanProgress.get()).isNotNull();
        assertThat(scanProgress.get().isRunning()).isTrue();
        assertThat(scanProgress.get().getStage()).isEqualTo("SCANNING_REFERENCES");
        assertThat(scanProgress.get().getStageLabel()).contains("残留");
        var completedProgress = progressService.snapshot("job-1");
        assertThat(completedProgress.isAvailable()).isTrue();
        assertThat(completedProgress.isRunning()).isFalse();
        assertThat(completedProgress.getStage()).isEqualTo("COMPLETED");
        assertThat(completedProgress.getProcessed()).isEqualTo(1);
        assertThat(completedProgress.getTotal()).isEqualTo(1);

        assertThat(result).isNotNull();
        assertThat(result.isPassed()).isTrue();
        assertThat(result.getFailures()).isEmpty();
        assertThat(result.getUnverifiable()).isEmpty();
        assertThat(result.getWarnings())
            .extracting(w -> w.getKind())
            .contains(HealthCheckWarningKind.SCAN_SCOPE);
        assertThat(result.getCleanupPreview().getEstimatedDelete()).containsExactly("old-1");
        assertThat(result.getCleanupPreview().getScanScopeNote())
            .contains("扫描公开 API 可读取的全部扩展记录");
        assertThat(job.getStatus().getLastHealthCheck()).isNotNull();
        assertThat(job.getStatus().getLastHealthCheck().getCleanupPreview()
            .getEstimatedDelete()).containsExactly("old-1");
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.AWAITING_CONFIRM);
        assertThat(item.getStatus().getSourceCheck().getStatus())
            .isEqualTo(SourceCheckStatus.OK);
    }

    @Test
    void missingNewAttachmentIsHardFailure() {
        job(JobPhase.AWAITING_CONFIRM, true);
        item();
        attachments.remove("new-1");

        var result = service.evaluate(jobRef.get(), items).block().result();

        assertThat(result.isPassed()).isFalse();
        assertThat(result.getFailures()).hasSize(1);
        assertThat(result.getFailures().get(0).getCode())
            .isEqualTo(HealthCheckCode.NEW_ATTACHMENT_MISSING);
        assertThat(result.getFailures().get(0).getItemName()).isEqualTo("item-1");
        assertThat(result.getFailures().get(0).getAttachmentName()).isEqualTo("old-1");
    }

    @Test
    void newAttachmentOfAnotherPolicyIsMissing() {
        job(JobPhase.AWAITING_CONFIRM, true);
        item();
        attachments.get("new-1").getSpec().setPolicyName("other-policy");

        var result = service.evaluate(jobRef.get(), items).block().result();

        assertThat(result.getFailures()).extracting(f -> f.getCode())
            .containsExactly(HealthCheckCode.NEW_ATTACHMENT_MISSING);
    }

    @Test
    void explicit404IsHardFailureWhile403AndDnsFailuresAreUnverifiable() {
        job(JobPhase.AWAITING_CONFIRM, true);
        item();
        when(httpClient.checkLink(anyString())).thenReturn(Mono.just(
            new LinkCheck(Reachability.UNREACHABLE, 404, "http_404", null, null)));
        var notFound = service.evaluate(jobRef.get(), items).block().result();
        assertThat(notFound.getFailures()).extracting(f -> f.getCode())
            .containsExactly(HealthCheckCode.NEW_URL_UNREACHABLE);
        assertThat(notFound.getUnverifiable()).isEmpty();

        when(httpClient.checkLink(anyString())).thenReturn(Mono.just(
            new LinkCheck(Reachability.UNVERIFIABLE, 403, "http_403", null, null)));
        var forbidden = service.evaluate(jobRef.get(), items).block().result();
        assertThat(forbidden.getFailures()).isEmpty();
        assertThat(forbidden.getUnverifiable()).extracting(u -> u.getCode())
            .containsExactly(HealthCheckCode.NEW_URL_UNVERIFIABLE);

        when(httpClient.checkLink(anyString())).thenReturn(Mono.just(
            new LinkCheck(Reachability.UNREACHABLE, 0, "dns_failed", null, null)));
        var dns = service.evaluate(jobRef.get(), items).block().result();
        assertThat(dns.getFailures()).isEmpty();
        assertThat(dns.getUnverifiable()).hasSize(1);
    }

    @Test
    void lengthAndContentTypeMismatchAreHardFailures() {
        job(JobPhase.AWAITING_CONFIRM, true);
        item();
        when(httpClient.checkLink(anyString())).thenReturn(Mono.just(reachable("image/png", 99L)));
        var lengthMismatch = service.evaluate(jobRef.get(), items).block().result();
        assertThat(lengthMismatch.getFailures()).extracting(f -> f.getCode())
            .containsExactly(HealthCheckCode.NEW_URL_CONTENT_MISMATCH);

        when(httpClient.checkLink(anyString())).thenReturn(Mono.just(reachable("video/mp4", 100L)));
        var typeMismatch = service.evaluate(jobRef.get(), items).block().result();
        assertThat(typeMismatch.getFailures()).extracting(f -> f.getCode())
            .containsExactly(HealthCheckCode.NEW_URL_CONTENT_MISMATCH);

        when(httpClient.checkLink(anyString())).thenReturn(Mono.just(
            reachable("application/octet-stream", 100L)));
        var generic = service.evaluate(jobRef.get(), items).block().result();
        assertThat(generic.getFailures()).isEmpty();
    }

    @Test
    void residualReferencesProduceWarningsAndRetainPreview() {
        job(JobPhase.AWAITING_CONFIRM, true);
        item();
        var scanned = new ScannedRecord(
            new RecordRef("content.halo.run", "v1alpha1", "Post", "post-1"),
            "Title", "/archives/p",
            List.of(new FieldHit("/spec/cover", List.of("item-1"), 1)), 1);
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(scanned), List.of(),
                java.util.Set.of("item-1"))));

        var result = service.evaluate(jobRef.get(), items).block().result();

        assertThat(result.getResidualReferences()).hasSize(1);
        assertThat(result.getResidualReferences().get(0).getRecord().getKind()).isEqualTo("Post");
        assertThat(result.getResidualReferences().get(0).getFields())
            .containsExactly("/spec/cover");
        assertThat(result.getWarnings()).anySatisfy(warning -> {
            assertThat(warning.getKind()).isEqualTo(HealthCheckWarningKind.RESIDUAL_REFERENCE);
            assertThat(warning.getRecord().getName()).isEqualTo("post-1");
            assertThat(warning.getFields()).containsExactly("/spec/cover");
        });
        assertThat(result.getCleanupPreview().getEstimatedRetainReferenced())
            .containsExactly("old-1");
        assertThat(result.getCleanupPreview().getEstimatedDelete()).isEmpty();
    }

    @Test
    void oldAttachmentChangesProduceWarningsAndOldAttachmentChanges() {
        job(JobPhase.AWAITING_CONFIRM, true);
        var item = item();
        var check = new SourceCheck(java.time.Instant.parse("2026-12-27T00:00:00Z"),
            SourceCheckStatus.CHANGED, List.of("permalink"));
        var warning = new RollbackWarning("item-1", "old-1", SourceCheckStatus.CHANGED,
            List.of("permalink"));
        when(warningService.evaluate(any(), any())).thenReturn(Mono.just(
            new RollbackWarningService.RollbackEvaluation(
                new RollbackWarningsResult("2026-12-27T00:00:00Z", List.of(warning),
                    new ArrayList<>()),
                Map.of("item-1", check))));

        var result = service.evaluateAndPersist("job-1", jobRef.get(), items).block();

        assertThat(result.getOldAttachmentChanges()).hasSize(1);
        assertThat(result.getOldAttachmentChanges().get(0).getStatus())
            .isEqualTo(SourceCheckStatus.CHANGED);
        assertThat(result.getOldAttachmentChanges().get(0).getChangedFields())
            .containsExactly("permalink");
        assertThat(result.getWarnings()).anySatisfy(w -> {
            assertThat(w.getKind()).isEqualTo(HealthCheckWarningKind.OLD_ATTACHMENT_CHANGED);
            assertThat(w.getItemName()).isEqualTo("item-1");
            assertThat(w.getAttachmentName()).isEqualTo("old-1");
            assertThat(w.getStatus()).isEqualTo(SourceCheckStatus.CHANGED);
            assertThat(w.getChangedFields()).containsExactly("permalink");
        });
        assertThat(item.getStatus().getSourceCheck().getStatus())
            .isEqualTo(SourceCheckStatus.CHANGED);
    }

    @Test
    void referenceScanErrorsBlockConfirmationAndRetainPreview() {
        job(JobPhase.AWAITING_CONFIRM, true);
        item();
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(),
                List.of(new RecordRef("content.halo.run", "v1alpha1", "Post", "post-1")),
                java.util.Set.of())));

        var result = service.healthCheck("job-1").block();

        assertThat(result).isNotNull();
        assertThat(result.isPassed()).isFalse();
        assertThat(result.getFailures()).anySatisfy(failure -> {
            assertThat(failure.getCode()).isEqualTo(HealthCheckCode.REFERENCE_SCAN_FAILED);
            assertThat(failure.getItemName()).contains("post-1");
            assertThat(failure.getAttachmentName()).isNotBlank();
            assertThat(failure.getReason()).contains("引用状态未知");
        });
        assertThat(result.getCleanupPreview().getEstimatedDelete()).isEmpty();
        assertThat(result.getCleanupPreview().getEstimatedRetainReferenced())
            .containsExactly("old-1");
    }

    @Test
    void rewriteDisabledPreviewDeletesAllAndNotesOldLinksBreak() {
        job(JobPhase.AWAITING_CONFIRM, false);
        item();
        var scanned = new ScannedRecord(
            new RecordRef("content.halo.run", "v1alpha1", "Post", "post-1"),
            "Title", null, List.of(new FieldHit("/spec/content", List.of("item-1"), 1)), 1);
        when(referenceScanService.scanByName(any())).thenReturn(Mono.just(
            new ReferenceScanService.ScanResult(List.of(scanned), List.of(),
                java.util.Set.of("item-1"))));

        var result = service.evaluate(jobRef.get(), items).block().result();

        assertThat(result.getCleanupPreview().getEstimatedDelete()).containsExactly("old-1");
        assertThat(result.getCleanupPreview().getEstimatedRetainReferenced()).isEmpty();
        assertThat(result.getCleanupPreview().getScanScopeNote()).contains("旧链接将立即失效");
        assertThat(result.getWarnings()).anySatisfy(
            w -> assertThat(w.getMessage()).contains("旧链接将立即失效"));
    }

    @Test
    void previewClassifiesSharedObjectAndPolicyMissing() {
        job(JobPhase.AWAITING_CONFIRM, true);
        item();
        when(cleanupService.sharedStorageObject(eq("source"), any(), any())).thenReturn(Mono.just(true));
        var shared = service.evaluate(jobRef.get(), items).block().result();
        assertThat(shared.getCleanupPreview().getEstimatedRetainSharedObject())
            .containsExactly("old-1");
        assertThat(shared.getCleanupPreview().getEstimatedDelete()).isEmpty();

        when(cleanupService.sharedStorageObject(eq("source"), any(), any())).thenReturn(Mono.just(false));
        when(cleanupService.targetPolicyAvailable("source")).thenReturn(Mono.just(false));
        var missing = service.evaluate(jobRef.get(), items).block().result();
        assertThat(missing.getCleanupPreview().getEstimatedPolicyMissing())
            .containsExactly("old-1");
        assertThat(missing.getCleanupPreview().getEstimatedDelete()).isEmpty();
    }

    @Test
    void sharedObjectCheckFailureRetainsPreviewInsteadOfFailingHealthCheck() {
        job(JobPhase.AWAITING_CONFIRM, false);
        item();
        when(cleanupService.sharedStorageObject(eq("source"), any(), any()))
            .thenReturn(Mono.error(new IllegalStateException("shared index failed")));

        var result = service.evaluate(jobRef.get(), items).block().result();

        assertThat(result.getCleanupPreview().getEstimatedRetainSharedObject())
            .containsExactly("old-1");
        assertThat(result.getCleanupPreview().getEstimatedDelete()).isEmpty();
    }
}
