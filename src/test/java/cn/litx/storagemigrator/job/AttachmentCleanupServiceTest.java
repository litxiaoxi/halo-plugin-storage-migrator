package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.model.TargetCleanupState;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.attachment.endpoint.AttachmentHandler;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

class AttachmentCleanupServiceTest {

    private ReactiveExtensionClient client;
    private AttachmentService attachmentService;
    private ExtensionGetter extensionGetter;
    private AttachmentCleanupService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        attachmentService = mock(AttachmentService.class);
        extensionGetter = mock(ExtensionGetter.class);
        service = new AttachmentCleanupService(client, attachmentService, extensionGetter,
            new AttachmentCleanupService.Timings(Duration.ofMillis(40), Duration.ofMillis(60),
                Duration.ofMillis(5)));
    }

    private static Attachment attachment(boolean withFinalizer) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName("new-1");
        if (withFinalizer) {
            metadata.setFinalizers(Set.of(MigrationConstants.FINALIZER_ATTACHMENT_MANAGER));
        }
        attachment.setMetadata(metadata);
        return attachment;
    }

    private void stubPolicyAvailable() {
        var policy = new Policy();
        var metadata = new Metadata();
        metadata.setName("target");
        policy.setMetadata(metadata);
        var spec = new Policy.PolicySpec();
        spec.setDisplayName("Target");
        spec.setTemplateName("local");
        spec.setConfigMapName("target-config");
        policy.setSpec(spec);
        when(client.fetch(Policy.class, "target")).thenReturn(Mono.just(policy));
        when(client.fetch(ConfigMap.class, "target-config")).thenReturn(Mono.just(new ConfigMap()));
        when(extensionGetter.getExtensions(AttachmentHandler.class))
            .thenReturn(Flux.just(mock(AttachmentHandler.class)));
    }

    @Test
    void missingRecordIsNormalizedToCleaned() {
        when(client.fetch(Attachment.class, "new-1")).thenReturn(Mono.empty());
        var result = service.cleanupNewAttachment("target", "new-1").block();
        assertThat(result).isEqualTo(
            new AttachmentCleanupService.CleanupResult(TargetCleanupState.CLEANED, null));
        verify(client, never()).delete(any());
    }

    @Test
    void blankNameReturnsNone() {
        var result = service.cleanupNewAttachment("target", " ").block();
        assertThat(result.state()).isEqualTo(TargetCleanupState.NONE);
    }

    @Test
    void missingTargetPolicyFailsWithoutDeleting() {
        var att = attachment(true);
        when(client.fetch(Attachment.class, "new-1")).thenReturn(Mono.just(att));
        when(client.fetch(Policy.class, "target")).thenReturn(Mono.empty());
        var result = service.cleanupNewAttachment("target", "new-1").block();
        assertThat(result.state()).isEqualTo(TargetCleanupState.FAILED);
        assertThat(result.error()).isEqualTo(AttachmentCleanupService.TARGET_POLICY_MISSING);
        verify(client, never()).delete(any());
    }

    @Test
    void missingHandlerFailsWithoutDeleting() {
        var att = attachment(true);
        when(client.fetch(Attachment.class, "new-1")).thenReturn(Mono.just(att));
        stubPolicyAvailable();
        when(extensionGetter.getExtensions(AttachmentHandler.class)).thenReturn(Flux.empty());
        var result = service.cleanupNewAttachment("target", "new-1").block();
        assertThat(result.state()).isEqualTo(TargetCleanupState.FAILED);
        assertThat(result.error()).isEqualTo(AttachmentCleanupService.TARGET_POLICY_MISSING);
        verify(client, never()).delete(any());
    }

    @Test
    void deletesRecordWithFinalizerAndWaitsForDisappearance() {
        var att = attachment(true);
        stubPolicyAvailable();
        when(client.fetch(eq(Attachment.class), eq("new-1"))).thenReturn(
            Mono.just(att), Mono.just(att), Mono.just(att), Mono.empty());
        when(client.delete(att)).thenReturn(Mono.just(att));
        var result = service.cleanupNewAttachment("target", "new-1").block();
        assertThat(result.state()).isEqualTo(TargetCleanupState.CLEANED);
        verify(client).delete(att);
        verify(attachmentService, never()).delete(any());
    }

    @Test
    void invokesHandlerDeleteWhenFinalizerNeverArrives() {
        var att = attachment(false);
        stubPolicyAvailable();
        var handlerDeleted = new AtomicBoolean(false);
        var afterFallbackFetches = new AtomicInteger();
        when(client.fetch(eq(Attachment.class), eq("new-1"))).thenAnswer(invocation -> {
            if (!handlerDeleted.get()) {
                return Mono.just(att);
            }
            return afterFallbackFetches.getAndIncrement() == 0
                ? Mono.just(att) : Mono.empty();
        });
        when(attachmentService.delete(att)).thenAnswer(invocation -> {
            handlerDeleted.set(true);
            return Mono.just(att);
        });
        when(client.delete(att)).thenReturn(Mono.just(att));
        var result = service.cleanupNewAttachment("target", "new-1").block();
        assertThat(result.state()).isEqualTo(TargetCleanupState.CLEANED);
        verify(attachmentService).delete(att);
        verify(client).delete(att);
    }

    @Test
    void deleteTimeoutReportsFailed() {
        var att = attachment(true);
        stubPolicyAvailable();
        when(client.fetch(eq(Attachment.class), eq("new-1"))).thenReturn(Mono.just(att));
        when(client.delete(att)).thenReturn(Mono.just(att));
        var result = service.cleanupNewAttachment("target", "new-1").block();
        assertThat(result.state()).isEqualTo(TargetCleanupState.FAILED);
        assertThat(result.error()).isEqualTo(AttachmentCleanupService.DELETE_TIMEOUT);
    }

    // ------------------------------------------------------------------ checked (shared object)

    private static Attachment attachmentWithLocation(String name, String location) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        metadata.setFinalizers(Set.of(MigrationConstants.FINALIZER_ATTACHMENT_MANAGER));
        var annotations = new LinkedHashMap<String, String>();
        annotations.put("storage.halo.run/local-relative-path", location);
        metadata.setAnnotations(annotations);
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setPolicyName("target");
        attachment.setSpec(spec);
        return attachment;
    }

    @Test
    void checkedCleanupRetainsSharedStorageObject() {
        var target = attachmentWithLocation("new-1", "upload/same.txt");
        var other = attachmentWithLocation("other-1", "upload/same.txt");
        when(client.fetch(Attachment.class, "new-1")).thenReturn(Mono.just(target));
        stubPolicyAvailable();
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(target, other));

        var result = service.cleanupNewAttachmentChecked("target", "new-1").block();

        assertThat(result.state()).isEqualTo(TargetCleanupState.RETAINED_SHARED_OBJECT);
        assertThat(result.error()).isNull();
        verify(client, never()).delete(any());
        verify(attachmentService, never()).delete(any());
    }

    @Test
    void uncheckedCleanupAlsoRetainsSharedStorageObject() {
        var target = attachmentWithLocation("new-1", "upload/same.txt");
        var other = attachmentWithLocation("other-1", "upload/same.txt");
        when(client.fetch(Attachment.class, "new-1")).thenReturn(Mono.just(target));
        stubPolicyAvailable();
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(target, other));

        var result = service.cleanupNewAttachment("target", "new-1").block();

        assertThat(result.state()).isEqualTo(TargetCleanupState.RETAINED_SHARED_OBJECT);
        verify(client, never()).delete(any());
        verify(attachmentService, never()).delete(any());
    }

    @Test
    void cleanupRetainsAttachmentWhenSharedIndexLoadFails() {
        var target = attachmentWithLocation("new-1", "upload/a.txt");
        when(client.fetch(Attachment.class, "new-1")).thenReturn(Mono.just(target));
        stubPolicyAvailable();
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("index load failed")));
        var cache = service.newSharedObjectCache();

        var result = service.cleanupNewAttachmentChecked("target", "new-1", cache).block();

        assertThat(result.state()).isEqualTo(TargetCleanupState.FAILED);
        assertThat(result.error()).isEqualTo(AttachmentCleanupService.SHARED_OBJECT_CHECK_FAILED);
        verify(client, never()).delete(any());
        verify(attachmentService, never()).delete(any());

        var second = attachmentWithLocation("new-2", "upload/b.txt");
        when(client.fetch(Attachment.class, "new-2")).thenReturn(Mono.just(second));
        var secondResult = service.cleanupNewAttachmentChecked("target", "new-2", cache).block();

        assertThat(secondResult.state()).isEqualTo(TargetCleanupState.FAILED);
        assertThat(secondResult.error())
            .isEqualTo(AttachmentCleanupService.SHARED_OBJECT_CHECK_FAILED);
        verify(client, never()).delete(any());
        verify(client, times(1)).listAll(eq(Attachment.class), any(ListOptions.class),
            any(Sort.class));
    }

    @Test
    void checkedCleanupDeletesWhenNoOtherAttachmentSharesObject() {
        var target = attachmentWithLocation("new-1", "upload/a.txt");
        var other = attachmentWithLocation("other-1", "upload/b.txt");
        stubPolicyAvailable();
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(target, other));
        when(client.fetch(eq(Attachment.class), eq("new-1"))).thenReturn(
            Mono.just(target), Mono.just(target), Mono.just(target), Mono.empty());
        when(client.delete(target)).thenReturn(Mono.just(target));

        var result = service.cleanupNewAttachmentChecked("target", "new-1").block();

        assertThat(result.state()).isEqualTo(TargetCleanupState.CLEANED);
        verify(client).delete(target);
    }

    @Test
    void checkedCleanupNormalizesMissingRecordWithoutListing() {
        when(client.fetch(Attachment.class, "new-1")).thenReturn(Mono.empty());

        var result = service.cleanupNewAttachmentChecked("target", "new-1").block();

        assertThat(result.state()).isEqualTo(TargetCleanupState.CLEANED);
        verify(client, never()).listAll(any(), any(ListOptions.class), any(Sort.class));
    }

    @Test
    void sharedCheckIgnoresDifferentPolicyOrTemplate() {
        var target = attachmentWithLocation("new-1", "upload/same.txt");
        var other = attachmentWithLocation("other-1", "upload/same.txt");
        other.getSpec().setPolicyName("another-policy");
        when(client.fetch(Attachment.class, "new-1")).thenReturn(Mono.just(target));
        stubPolicyAvailable();
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(other));

        var shared = service.sharedStorageObject("target", target).block();

        assertThat(shared).isFalse();
    }

    // ------------------------------------------------------------------ old attachments

    @Test
    void oldCleanupNormalizesMissingRecordToDeleted() {
        when(client.fetch(Attachment.class, "old-1")).thenReturn(Mono.empty());

        var result = service.cleanupOldAttachmentChecked("source", "old-1").block();

        assertThat(result.state()).isEqualTo(cn.litx.storagemigrator.model.OldAttachmentCleanupState.DELETED);
        assertThat(result.error()).isNull();
        verify(client, never()).delete(any());
    }

    @Test
    void oldCleanupRetainsSharedStorageObject() {
        var old = attachmentWithLocation("old-1", "upload/same.txt");
        var other = attachmentWithLocation("other-1", "upload/same.txt");
        when(client.fetch(Attachment.class, "old-1")).thenReturn(Mono.just(old));
        stubPolicyAvailable();
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(old, other));

        var result = service.cleanupOldAttachmentChecked("target", "old-1").block();

        assertThat(result.state()).isEqualTo(
            cn.litx.storagemigrator.model.OldAttachmentCleanupState.RETAINED_SHARED_OBJECT);
        verify(client, never()).delete(any());
    }

    @Test
    void oldCleanupRetainsWhenSharedIndexLoadFails() {
        var old = attachmentWithLocation("new-1", "upload/a.txt");
        when(client.fetch(Attachment.class, "new-1")).thenReturn(Mono.just(old));
        stubPolicyAvailable();
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("index load failed")));

        var result = service.cleanupOldAttachmentChecked("target", "new-1").block();

        assertThat(result.state()).isEqualTo(
            cn.litx.storagemigrator.model.OldAttachmentCleanupState.CLEANUP_FAILED);
        assertThat(result.error()).isEqualTo(AttachmentCleanupService.SHARED_OBJECT_CHECK_FAILED);
        verify(client, never()).delete(any());
        verify(attachmentService, never()).delete(any());
    }

    @Test
    void oldCleanupMissingPolicyFailsWithoutDeleting() {
        var old = attachment(true);
        when(client.fetch(Attachment.class, "new-1")).thenReturn(Mono.just(old));
        when(client.fetch(Policy.class, "target")).thenReturn(Mono.empty());

        var result = service.cleanupOldAttachmentChecked("target", "new-1").block();

        assertThat(result.state()).isEqualTo(
            cn.litx.storagemigrator.model.OldAttachmentCleanupState.CLEANUP_FAILED);
        assertThat(result.error()).isEqualTo(AttachmentCleanupService.OLD_POLICY_MISSING);
        verify(client, never()).delete(any());
    }

    @Test
    void oldCleanupDeletesRecordAndWaitsForDisappearance() {
        var old = attachment(true);
        stubPolicyAvailable();
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(old));
        when(client.fetch(eq(Attachment.class), eq("new-1"))).thenReturn(
            Mono.just(old), Mono.just(old), Mono.just(old), Mono.empty());
        when(client.delete(old)).thenReturn(Mono.just(old));

        var result = service.cleanupOldAttachmentChecked("target", "new-1").block();

        assertThat(result.state()).isEqualTo(
            cn.litx.storagemigrator.model.OldAttachmentCleanupState.DELETED);
        verify(client).delete(old);
        verify(attachmentService, never()).delete(any());
    }

    @Test
    void checkedCleanupSkipsListingWhenAttachmentHasNoLocationInfo() {
        var target = attachment(true);
        stubPolicyAvailable();
        when(client.fetch(eq(Attachment.class), eq("new-1"))).thenReturn(
            Mono.just(target), Mono.just(target), Mono.just(target), Mono.empty());
        when(client.delete(target)).thenReturn(Mono.just(target));

        var result = service.cleanupNewAttachmentChecked("target", "new-1").block();

        assertThat(result.state()).isEqualTo(TargetCleanupState.CLEANED);
        verify(client, never()).listAll(any(), any(ListOptions.class), any(Sort.class));
    }

    @Test
    void sharedObjectCacheLoadsPolicyAttachmentsOnce() {
        var target = attachmentWithLocation("new-1", "upload/a.txt");
        var other = attachmentWithLocation("other-1", "upload/b.txt");
        stubPolicyAvailable();
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(target, other));
        var cache = service.newSharedObjectCache();

        assertThat(cache.isShared("target", target).block()).isFalse();
        assertThat(cache.isShared("target", other).block()).isFalse();

        verify(client, times(1)).listAll(eq(Attachment.class), any(ListOptions.class),
            any(Sort.class));
    }
}
