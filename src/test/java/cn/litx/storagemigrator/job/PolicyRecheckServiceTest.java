package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.PolicyConstraints;
import cn.litx.storagemigrator.model.PolicyRecheck;
import cn.litx.storagemigrator.model.PolicyRecheckState;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.TargetPolicySnapshot;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.policy.ParsedPolicyConfig;
import cn.litx.storagemigrator.policy.PolicyCompatibilityService;
import cn.litx.storagemigrator.policy.PolicyService;
import cn.litx.storagemigrator.policy.PolicySummary;
import cn.litx.storagemigrator.policy.PrecheckReason;
import cn.litx.storagemigrator.policy.ResolvedPolicy;
import cn.litx.storagemigrator.support.HaloJson;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class PolicyRecheckServiceTest {

    private ReactiveExtensionClient client;
    private PolicyService policyService;
    private PolicyCompatibilityService compatibilityService;
    private ExtensionOps extensionOps;
    private PolicyRecheckService service;
    private final AtomicReference<MigrationJob> persistedJob = new AtomicReference<>();
    private final AtomicReference<MigrationItem> persistedItem = new AtomicReference<>();

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        policyService = mock(PolicyService.class);
        compatibilityService = mock(PolicyCompatibilityService.class);
        extensionOps = mock(ExtensionOps.class);
        service = new PolicyRecheckService(client, policyService, compatibilityService,
            extensionOps);
        persistedJob.set(null);
        persistedItem.set(null);
        when(extensionOps.update(eq(MigrationJob.class), eq("job-1"),
            any(Consumer.class), any(Consumer.class))).thenAnswer(invocation -> {
                Consumer<MigrationJob> mutation = invocation.getArgument(2);
                var copy = HaloJson.mapper().convertValue(
                    persistedJob.get(), MigrationJob.class);
                mutation.accept(copy);
                persistedJob.set(copy);
                return Mono.just(copy);
            });
        when(extensionOps.update(eq(MigrationItem.class), eq("item-1"),
            any(Consumer.class), any(Consumer.class))).thenAnswer(invocation -> {
                Consumer<MigrationItem> mutation = invocation.getArgument(2);
                var copy = HaloJson.mapper().convertValue(
                    persistedItem.get(), MigrationItem.class);
                mutation.accept(copy);
                persistedItem.set(copy);
                return Mono.just(copy);
            });
    }

    private static MigrationJob job(long policyVersion, long configVersion,
        PolicyRecheckState recheckState) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName("job-1");
        job.setMetadata(metadata);
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setAttachmentNames(List.of("old-1"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(false);
        spec.setOptions(options);
        var snapshot = new TargetPolicySnapshot("cm-1", configVersion, policyVersion,
            new PolicyConstraints());
        spec.setTargetPolicySnapshot(snapshot);
        spec.setCreatedBy("admin");
        var status = job.ensureStatus();
        status.setPhase(cn.litx.storagemigrator.model.JobPhase.RUNNING);
        status.setPauseRequested(false);
        List<PolicyRecheck.Failure> failures = recheckState == PolicyRecheckState.FAILED
            ? List.of(new PolicyRecheck.Failure("old-1", "FILE_TOO_LARGE: too big"))
            : List.of();
        status.setPolicyRecheck(new PolicyRecheck(recheckState, null, null, null, failures));
        return job;
    }

    private static MigrationItem item() {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName("item-1");
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName("old-1");
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setSourceSnapshot(new SourceSnapshot());
        var status = item.ensureStatus();
        status.setUploadState(UploadState.PENDING);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        return item;
    }

    private static Policy policy(long version) {
        var policy = new Policy();
        var metadata = new Metadata();
        metadata.setName("target");
        metadata.setVersion(version);
        policy.setMetadata(metadata);
        var spec = new Policy.PolicySpec();
        spec.setDisplayName("Target");
        spec.setTemplateName("local");
        spec.setConfigMapName("cm-1");
        policy.setSpec(spec);
        return policy;
    }

    private static ConfigMap configMap(long version) {
        var configMap = new ConfigMap();
        var metadata = new Metadata();
        metadata.setName("cm-1");
        metadata.setVersion(version);
        configMap.setMetadata(metadata);
        return configMap;
    }

    private static Attachment attachment() {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName("old-1");
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setDisplayName("a.png");
        spec.setSize(10L);
        spec.setMediaType("image/png");
        attachment.setSpec(spec);
        return attachment;
    }

    @Test
    void unchangedVersionsPersistPassedWithoutRecheck() {
        var job = job(5L, 7L, PolicyRecheckState.PENDING);
        persistedJob.set(job);
        var item = item();
        persistedItem.set(item);
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(client.fetch(Policy.class, "target")).thenReturn(Mono.just(policy(5L)));
        when(client.fetch(ConfigMap.class, "cm-1")).thenReturn(Mono.just(configMap(7L)));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(new ArrayList<>(List.of(item))));

        service.ensureRechecked("job-1").block();

        var recheck = persistedJob.get().getStatus().getPolicyRecheck();
        assertThat(recheck.getState()).isEqualTo(PolicyRecheckState.PASSED);
        assertThat(recheck.getCheckedAt()).isNotNull();
        assertThat(recheck.getPolicyVersion()).isEqualTo(5L);
        assertThat(recheck.getConfigMapVersion()).isEqualTo(7L);
        assertThat(recheck.getFailures()).isEmpty();
        verify(compatibilityService, never()).check(any(), any());
        verify(policyService, never()).resolve(any(Policy.class));
    }

    @Test
    void changedVersionRechecksAndMarksPendingItemsFailed() {
        var job = job(5L, 7L, PolicyRecheckState.PENDING);
        persistedJob.set(job);
        var item = item();
        persistedItem.set(item);
        var updatedPolicy = policy(6L);
        var resolved = new ResolvedPolicy(updatedPolicy,
            new PolicySummary("target", "Target", "local", "cm-1", "LOCAL_VALIDATOR", true,
                new PolicyConstraints()),
            ParsedPolicyConfig.valid(new PolicyConstraints()));
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(client.fetch(Policy.class, "target")).thenReturn(Mono.just(updatedPolicy));
        when(client.fetch(ConfigMap.class, "cm-1")).thenReturn(Mono.just(configMap(7L)));
        when(policyService.resolve(updatedPolicy)).thenReturn(Mono.just(resolved));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(new ArrayList<>(List.of(item))));
        when(client.fetch(Attachment.class, "old-1")).thenReturn(Mono.just(attachment()));
        when(compatibilityService.check(any(Attachment.class), eq(resolved)))
            .thenReturn(List.of(PrecheckReason.of(PrecheckReason.FILE_TOO_LARGE, "too big")));

        service.ensureRechecked("job-1").block();

        var recheck = persistedJob.get().getStatus().getPolicyRecheck();
        assertThat(recheck.getState()).isEqualTo(PolicyRecheckState.FAILED);
        assertThat(recheck.getPolicyVersion()).isEqualTo(6L);
        assertThat(recheck.getFailures()).hasSize(1);
        assertThat(recheck.getFailures().get(0).getAttachmentName()).isEqualTo("old-1");
        assertThat(recheck.getFailures().get(0).getReason()).startsWith("FILE_TOO_LARGE");
        assertThat(recheck.getFailures().get(0).getReason()).contains("too big");

        var failedItem = persistedItem.get();
        assertThat(failedItem.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(failedItem.getStatus().getError().getCode()).isEqualTo("FILE_TOO_LARGE");
        assertThat(failedItem.getStatus().getError().getMessage()).isEqualTo("too big");
    }

    @Test
    void persistedFailureIsReappliedIdempotentlyWithoutRecheck() {
        var job = job(6L, 7L, PolicyRecheckState.FAILED);
        persistedJob.set(job);
        var item = item();
        persistedItem.set(item);
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(new ArrayList<>(List.of(item))));

        service.ensureRechecked("job-1").block();

        verify(client, never()).fetch(eq(Policy.class), any());
        assertThat(persistedItem.get().getStatus().getUploadState())
            .isEqualTo(UploadState.FAILED);
        assertThat(persistedItem.get().getStatus().getError().getCode())
            .isEqualTo("FILE_TOO_LARGE");
    }

    @Test
    void reasonParsingAndFormatting() {
        assertThat(PolicyRecheckService.formatReasons(List.of(
            PrecheckReason.of("FILE_TOO_LARGE", "too big"))))
            .isEqualTo("FILE_TOO_LARGE: too big");
        var parsed = PolicyRecheckService.parseReason("FILE_TOO_LARGE: too big");
        assertThat(parsed.code()).isEqualTo("FILE_TOO_LARGE");
        assertThat(parsed.message()).isEqualTo("too big");
        assertThat(PolicyRecheckService.parseReason("plain").code())
            .isEqualTo(PolicyRecheckService.FALLBACK_CODE);
    }
}
