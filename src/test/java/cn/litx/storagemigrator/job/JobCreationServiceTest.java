package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.PolicyConstraints;
import cn.litx.storagemigrator.model.PolicyRecheckState;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.policy.ParsedPolicyConfig;
import cn.litx.storagemigrator.policy.PolicyCompatibilityService;
import cn.litx.storagemigrator.policy.PolicySummary;
import cn.litx.storagemigrator.policy.PrecheckReason;
import cn.litx.storagemigrator.policy.ResolvedPolicy;
import cn.litx.storagemigrator.scan.AttachmentLineageService;
import cn.litx.storagemigrator.scan.MigrationSelectionService;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.JobCreateRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import cn.litx.storagemigrator.web.dto.JobOptions;
import cn.litx.storagemigrator.web.dto.PrecheckFailureItem;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class JobCreationServiceTest {

    private ReactiveExtensionClient client;
    private MigrationSelectionService selectionService;
    private PolicyCompatibilityService compatibilityService;
    private MigrationLockService lockService;
    private ExtensionOps extensionOps;
    private JobQueryService jobQueryService;
    private TransferRunner transferRunner;
    private TransferProgressService progressService;
    private JobCreationService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        selectionService = mock(MigrationSelectionService.class);
        compatibilityService = mock(PolicyCompatibilityService.class);
        lockService = mock(MigrationLockService.class);
        extensionOps = mock(ExtensionOps.class);
        jobQueryService = mock(JobQueryService.class);
        transferRunner = mock(TransferRunner.class);
        progressService = mock(TransferProgressService.class);
        service = new JobCreationService(client, selectionService, compatibilityService,
            lockService, extensionOps, jobQueryService, transferRunner, progressService);
        when(jobQueryService.refreshDerivedStatus(anyString())).thenReturn(Mono.empty());
    }

    private static Attachment attachment(String name) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setDisplayName("cover.png");
        spec.setPolicyName("source");
        spec.setGroupName("default");
        spec.setOwnerName("admin");
        spec.setMediaType("image/png");
        spec.setSize(123L);
        spec.setTags(Set.of("blog"));
        attachment.setSpec(spec);
        return attachment;
    }

    private static ResolvedPolicy resolvedPolicy(String name, long version) {
        var policy = new Policy();
        var metadata = new Metadata();
        metadata.setName(name);
        metadata.setVersion(version);
        policy.setMetadata(metadata);
        var spec = new Policy.PolicySpec();
        spec.setDisplayName(name);
        spec.setTemplateName("local");
        spec.setConfigMapName("cm-1");
        policy.setSpec(spec);
        var config = ParsedPolicyConfig.valid(new PolicyConstraints(1000L,
            List.of("IMAGE"), List.of(".png")));
        return new ResolvedPolicy(policy,
            new PolicySummary(name, name, "local", "cm-1", "LOCAL_VALIDATOR", true,
                config.constraints()), config);
    }

    private static MigrationSelectionService.Selection selection() {
        var target = resolvedPolicy("target", 3L);
        var source = resolvedPolicy("source", 2L);
        var attachments = List.of(attachment("old-1"));
        return new MigrationSelectionService.Selection("source", "target", source, target,
            attachments, attachments, AttachmentLineageService.UrlCatalog.empty(),
            new cn.litx.storagemigrator.match.UrlPatternBuilder(Optional.empty()));
    }

    private static JobCreateRequest request() {
        var request = new JobCreateRequest();
        request.setSourcePolicyName("source");
        request.setTargetPolicyName("target");
        request.setAttachmentNames(List.of("old-1"));
        return request;
    }

    private static ConfigMap configMap() {
        var configMap = new ConfigMap();
        var metadata = new Metadata();
        metadata.setName("cm-1");
        metadata.setVersion(9L);
        configMap.setMetadata(metadata);
        return configMap;
    }

    private static MigrationLock lock(String jobName, LockPurpose purpose) {
        var lock = new MigrationLock();
        var metadata = new Metadata();
        metadata.setName("migration-lock");
        lock.setMetadata(metadata);
        var spec = lock.ensureSpec();
        spec.setActiveJobName(jobName);
        spec.setPurpose(purpose);
        spec.setCreatedAt(Instant.now());
        spec.setCreatedBy("admin");
        return lock;
    }

    @Test
    void rejectsCreationTimeDispositionSelection() {
        var request = request();
        request.setOldAttachmentDisposition("KEEP_OLD");
        assertThatThrownBy(() -> service.create(request, "admin").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(400);
                assertThat(migrationError.code()).isEqualTo("migration.request.invalid");
                assertThat(migrationError.details())
                    .containsEntry("field", "oldAttachmentDisposition");
            });
        verify(selectionService, never()).resolve(any(), any(), any());

        var nested = request();
        nested.setOptions(new JobOptions(true));
        nested.getOptions().setNewAttachmentDisposition("DELETE_NEW");
        assertThatThrownBy(() -> service.create(nested, "admin").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).details())
                .containsEntry("field", "options.newAttachmentDisposition"));
    }

    @Test
    void rejectsIncompatibleAttachmentsBeforeLocking() {
        var selection = selection();
        when(selectionService.resolve("source", "target", List.of("old-1")))
            .thenReturn(Mono.just(selection));
        when(compatibilityService.check(any(), any())).thenReturn(List.of(
            PrecheckReason.of(PrecheckReason.FILE_TOO_LARGE, "too big")));
        assertThatThrownBy(() -> service.create(request(), "admin").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(422);
                assertThat(migrationError.code()).isEqualTo("migration.precheck.incompatible");
                @SuppressWarnings("unchecked")
                var items = (List<PrecheckFailureItem>) migrationError.details().get("items");
                assertThat(items).hasSize(1);
                assertThat(items.get(0).getAttachmentName()).isEqualTo("old-1");
                assertThat(items.get(0).getReasonCode()).isEqualTo("FILE_TOO_LARGE");
            });
        verify(lockService, never()).tryAcquire(any(), any(), any());
    }

    @Test
    void returns409WithActiveJobDetailsWhenLockHeld() {
        when(selectionService.resolve("source", "target", List.of("old-1")))
            .thenReturn(Mono.just(selection()));
        when(compatibilityService.check(any(), any())).thenReturn(List.of());
        when(lockService.tryAcquire(anyString(), eq(LockPurpose.MIGRATION), eq("admin")))
            .thenReturn(Mono.just(new MigrationLockService.AcquireResult(false,
                lock("job-active", LockPurpose.MIGRATION))));
        var activeJob = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-active");
        activeJob.setMetadata(metadata);
        activeJob.ensureStatus().setPhase(JobPhase.RUNNING);
        when(client.fetch(MigrationJob.class, "job-active")).thenReturn(Mono.just(activeJob));

        assertThatThrownBy(() -> service.create(request(), "admin").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(409);
                assertThat(migrationError.code()).isEqualTo("migration.task.alreadyActive");
                assertThat(migrationError.details())
                    .containsEntry("activeJobName", "job-active")
                    .containsEntry("phase", "RUNNING")
                    .containsEntry("purpose", "MIGRATION");
            });
    }

    @Test
    void createsJobItemsAndStartsTransfer() {
        when(selectionService.resolve("source", "target", List.of("old-1")))
            .thenReturn(Mono.just(selection()));
        when(compatibilityService.check(any(), any())).thenReturn(List.of());
        var jobNameRef = new AtomicReference<String>();
        when(lockService.tryAcquire(anyString(), eq(LockPurpose.MIGRATION), eq("admin")))
            .thenAnswer(invocation -> {
                var jobName = (String) invocation.getArgument(0);
                jobNameRef.set(jobName);
                return Mono.just(new MigrationLockService.AcquireResult(true,
                    lock(jobName, LockPurpose.MIGRATION)));
            });
        when(client.fetch(ConfigMap.class, "cm-1")).thenReturn(Mono.just(configMap()));
        var createdJob = new AtomicReference<MigrationJob>();
        when(client.create(any(MigrationJob.class))).thenAnswer(invocation -> {
            var job = (MigrationJob) invocation.getArgument(0);
            createdJob.set(job);
            return Mono.just(job);
        });
        var createdItem = new AtomicReference<MigrationItem>();
        when(client.create(any(MigrationItem.class))).thenAnswer(invocation -> {
            var item = (MigrationItem) invocation.getArgument(0);
            createdItem.set(item);
            return Mono.just(item);
        });
        when(jobQueryService.detail(anyString(), eq(false))).thenAnswer(invocation ->
            Mono.just(new JobDetail()));

        var detail = service.create(request(), "admin").block();
        assertThat(detail).isNotNull();
        var job = createdJob.get();
        assertThat(job).isNotNull();
        assertThat(job.getMetadata().getName()).isEqualTo(jobNameRef.get());
        assertThat(job.getSpec().getSourcePolicyName()).isEqualTo("source");
        assertThat(job.getSpec().getTargetPolicyName()).isEqualTo("target");
        assertThat(job.getSpec().getAttachmentNames()).containsExactly("old-1");
        assertThat(job.getSpec().getOptions().getRewriteReferences()).isNull();
        assertThat(job.getSpec().getCreatedBy()).isEqualTo("admin");
        var snapshot = job.getSpec().getTargetPolicySnapshot();
        assertThat(snapshot.getConfigMapName()).isEqualTo("cm-1");
        assertThat(snapshot.getConfigMapVersion()).isEqualTo(9L);
        assertThat(snapshot.getPolicyVersion()).isEqualTo(3L);
        assertThat(snapshot.getParsedConstraints().getMaxFileSize()).isEqualTo(1000L);
        assertThat(job.getStatus().getPhase()).isEqualTo(JobPhase.RUNNING);
        assertThat(job.getStatus().getAttachmentCount()).isEqualTo(1);
        assertThat(job.getStatus().getPolicyRecheck().getState())
            .isEqualTo(PolicyRecheckState.PENDING);
        assertThat(job.getStatus().getPauseRequested()).isFalse();
        assertThat(job.getStatus().getStartedAt()).isNotNull();
        assertThat(job.getStatus().getTotalBytes()).isEqualTo(123L);

        var item = createdItem.get();
        assertThat(item).isNotNull();
        assertThat(item.getSpec().getJobName()).isEqualTo(jobNameRef.get());
        assertThat(item.getSpec().getAttachmentName()).isEqualTo("old-1");
        assertThat(item.getSpec().getSourceSnapshot().getDisplayName()).isEqualTo("cover.png");
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.PENDING);
        assertThat(item.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.NONE);
        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.KEPT);
        assertThat(item.getStatus().getTotalBytes()).isEqualTo(123L);

        verify(transferRunner).start(jobNameRef.get());
        verify(jobQueryService).refreshDerivedStatus(jobNameRef.get());
        verify(jobQueryService).detail(jobNameRef.get(), false);
    }

    @Test
    void stopsSchedulingItemCreatesAfterFirstFailure() {
        var target = resolvedPolicy("target", 3L);
        var source = resolvedPolicy("source", 2L);
        var attachments = List.of(attachment("old-1"), attachment("old-2"), attachment("old-3"));
        var selection = new MigrationSelectionService.Selection("source", "target", source,
            target, attachments, attachments, AttachmentLineageService.UrlCatalog.empty(),
            new cn.litx.storagemigrator.match.UrlPatternBuilder(Optional.empty()));
        var request = request();
        request.setAttachmentNames(List.of("old-1", "old-2", "old-3"));
        when(selectionService.resolve("source", "target", request.getAttachmentNames()))
            .thenReturn(Mono.just(selection));
        when(compatibilityService.check(any(), any())).thenReturn(List.of());
        when(lockService.tryAcquire(anyString(), eq(LockPurpose.MIGRATION), eq("admin")))
            .thenAnswer(invocation -> Mono.just(new MigrationLockService.AcquireResult(true,
                lock((String) invocation.getArgument(0), LockPurpose.MIGRATION))));
        when(client.fetch(ConfigMap.class, "cm-1")).thenReturn(Mono.just(configMap()));
        when(client.create(any(MigrationJob.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(client.create(any(MigrationItem.class)))
            .thenReturn(Mono.error(new IllegalStateException("boom")));
        when(extensionOps.listItems(anyString())).thenReturn(Mono.just(List.of()));
        when(extensionOps.deleteIfExists(eq(MigrationJob.class), anyString()))
            .thenReturn(Mono.just(true));
        when(lockService.releaseBestEffort(anyString(), eq(LockPurpose.MIGRATION)))
            .thenReturn(Mono.empty());

        assertThatThrownBy(() -> service.create(request, "admin").block())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("boom");

        verify(client, org.mockito.Mockito.times(1)).create(any(MigrationItem.class));
        verify(transferRunner, never()).start(anyString());
    }

    @Test
    void failureAfterLockReleasesLockAndCleansUp() {
        when(selectionService.resolve("source", "target", List.of("old-1")))
            .thenReturn(Mono.just(selection()));
        when(compatibilityService.check(any(), any())).thenReturn(List.of());
        when(lockService.tryAcquire(anyString(), eq(LockPurpose.MIGRATION), eq("admin")))
            .thenReturn(Mono.just(new MigrationLockService.AcquireResult(true,
                lock("job-x", LockPurpose.MIGRATION))));
        when(client.fetch(ConfigMap.class, "cm-1")).thenReturn(Mono.just(configMap()));
        when(client.create(any(MigrationJob.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(client.create(any(MigrationItem.class)))
            .thenReturn(Mono.error(new IllegalStateException("boom")));
        when(extensionOps.listItems(anyString())).thenReturn(Mono.just(List.of()));
        when(extensionOps.deleteIfExists(eq(MigrationJob.class), anyString()))
            .thenReturn(Mono.just(true));
        when(lockService.releaseBestEffort(anyString(), eq(LockPurpose.MIGRATION)))
            .thenReturn(Mono.empty());

        assertThatThrownBy(() -> service.create(request(), "admin").block())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("boom");
        verify(lockService).releaseBestEffort(anyString(), eq(LockPurpose.MIGRATION));
        verify(extensionOps).deleteIfExists(eq(MigrationJob.class), anyString());
        verify(transferRunner, never()).start(anyString());
    }

    @Test
    void rejectsCreationTimeRewriteDecision() {
        var request = request();
        request.setOptions(new JobOptions(false));
        assertThatThrownBy(() -> service.create(request, "admin").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(400);
                assertThat(migrationError.code()).isEqualTo("migration.request.invalid");
                assertThat(migrationError.details())
                    .containsEntry("field", "options.rewriteReferences")
                    .containsEntry("reason", "not_allowed_at_creation");
            });
        verify(selectionService, never()).resolve(any(), any(), any());
    }
}
