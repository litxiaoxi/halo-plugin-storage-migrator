package cn.litx.storagemigrator.confirm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.job.JobQueryService;
import cn.litx.storagemigrator.model.ForceFinalizeTarget;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.dto.ForceFinalizeRequest;
import cn.litx.storagemigrator.web.dto.JobDetail;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class ForceFinalizeServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private JobQueryService jobQueryService;
    private ForceFinalizeService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final AtomicReference<MigrationItem> itemRef = new AtomicReference<>();
    private final Map<String, Attachment> attachments = new LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        jobQueryService = mock(JobQueryService.class);
        service = new ForceFinalizeService(client, extensionOps, jobQueryService,
            Duration.ofMillis(30), Duration.ofMillis(5));

        when(client.fetch(eq(MigrationJob.class), anyString())).thenReturn(Mono.empty());
        when(client.fetch(eq(MigrationItem.class), anyString())).thenReturn(Mono.empty());
        when(client.fetch(eq(MigrationJob.class), eq("job-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(client.fetch(eq(MigrationItem.class), eq("item-1")))
            .thenAnswer(invocation -> Mono.justOrEmpty(itemRef.get()));
        when(client.fetch(eq(Attachment.class), anyString()))
            .thenAnswer(invocation -> Mono.justOrEmpty(
                attachments.get((String) invocation.getArgument(1))));
        when(client.update(any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(client.delete(any(Attachment.class)))
            .thenAnswer(invocation -> {
                var attachment = (Attachment) invocation.getArgument(0);
                attachments.remove(attachment.getMetadata().getName());
                return Mono.just(attachment);
            });
        when(extensionOps.update(eq(MigrationItem.class), eq("item-1"), any(), any()))
            .thenAnswer(invocation -> {
                var item = itemRef.get();
                Consumer<MigrationItem> mutation = invocation.getArgument(2);
                mutation.accept(item);
                return Mono.just(item);
            });
        when(jobQueryService.detail("job-1", false)).thenReturn(Mono.just(new JobDetail()));
        when(jobQueryService.refreshDerivedStatus("job-1")).thenReturn(Mono.empty());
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

    private MigrationItem item(OldAttachmentCleanupState oldState, TargetCleanupState newState) {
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
        status.setUploadState(UploadState.TRANSFERRED);
        status.setNewAttachmentName("new-1");
        status.setOldAttachmentCleanupState(oldState);
        status.setOldAttachmentCleanupError(
            oldState == OldAttachmentCleanupState.CLEANUP_FAILED ? "OLD_POLICY_MISSING" : null);
        status.setTargetCleanupState(newState);
        status.setTargetCleanupError(
            newState == TargetCleanupState.FAILED ? "TARGET_POLICY_MISSING" : null);
        itemRef.set(item);
        return item;
    }

    private Attachment attachment(String name, boolean withFinalizer, boolean terminating) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        if (withFinalizer) {
            metadata.setFinalizers(Set.of(MigrationConstants.FINALIZER_ATTACHMENT_MANAGER));
        }
        if (terminating) {
            metadata.setDeletionTimestamp(Instant.parse("2026-12-27T00:00:00Z"));
        }
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setPolicyName("source");
        attachment.setSpec(spec);
        attachments.put(name, attachment);
        return attachment;
    }

    private static ForceFinalizeRequest request(Boolean confirm, String reason, String target) {
        var request = new ForceFinalizeRequest();
        request.setConfirm(confirm);
        request.setReason(reason);
        request.setTarget(target);
        return request;
    }

    private static void assertMigrationError(Runnable action, int status, String code) {
        assertThatThrownBy(action::run).isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.status().value()).isEqualTo(status);
                assertThat(migrationError.code()).isEqualTo(code);
            });
    }

    @Test
    void missingTargetReturns400() {
        job(JobPhase.COMPLETED);
        item(OldAttachmentCleanupState.CLEANUP_FAILED, TargetCleanupState.NONE);
        assertMigrationError(() -> service.forceFinalize("job-1", "item-1",
            request(true, "reason", null), "admin").block(), 400, "migration.request.invalid");
        assertMigrationError(() -> service.forceFinalize("job-1", "item-1",
            request(true, "reason", "BOGUS"), "admin").block(), 400, "migration.request.invalid");
    }

    @Test
    void missingJobOrItemReturns404() {
        job(JobPhase.COMPLETED);
        item(OldAttachmentCleanupState.CLEANUP_FAILED, TargetCleanupState.NONE);
        assertMigrationError(() -> service.forceFinalize("missing", "item-1",
            request(true, "reason", "OLD_ATTACHMENT"), "admin").block(), 404,
            "migration.job.notFound");
        assertMigrationError(() -> service.forceFinalize("job-1", "missing",
            request(true, "reason", "OLD_ATTACHMENT"), "admin").block(), 404,
            "migration.item.notFound");
    }

    @Test
    void missingConfirmOrReasonReturns422() {
        job(JobPhase.COMPLETED);
        item(OldAttachmentCleanupState.CLEANUP_FAILED, TargetCleanupState.NONE);
        assertMigrationError(() -> service.forceFinalize("job-1", "item-1",
            request(false, "reason", "OLD_ATTACHMENT"), "admin").block(), 422,
            "migration.job.confirmRequired");
        assertMigrationError(() -> service.forceFinalize("job-1", "item-1",
            request(true, "  ", "OLD_ATTACHMENT"), "admin").block(), 422,
            "migration.job.reasonRequired");
    }

    @Test
    void nonTerminalJobReturns409() {
        job(JobPhase.CLEANING);
        item(OldAttachmentCleanupState.CLEANUP_FAILED, TargetCleanupState.NONE);
        assertMigrationError(() -> service.forceFinalize("job-1", "item-1",
            request(true, "reason", "OLD_ATTACHMENT"), "admin").block(), 409,
            "migration.job.invalidState");
    }

    @Test
    void nonFailureStateWithoutTerminatingRecordReturns409() {
        job(JobPhase.COMPLETED);
        item(OldAttachmentCleanupState.DELETED, TargetCleanupState.NONE);
        attachment("old-1", true, false);
        assertMigrationError(() -> service.forceFinalize("job-1", "item-1",
            request(true, "reason", "OLD_ATTACHMENT"), "admin").block(), 409,
            "migration.job.invalidState");
    }

    @Test
    void missingAttachmentRecordReturns409() {
        job(JobPhase.COMPLETED);
        item(OldAttachmentCleanupState.CLEANUP_FAILED, TargetCleanupState.NONE);
        assertMigrationError(() -> service.forceFinalize("job-1", "item-1",
            request(true, "reason", "OLD_ATTACHMENT"), "admin").block(), 409,
            "migration.job.invalidState");
    }

    @Test
    void forceFinalizeOldAttachmentClearsFinalizerDeletesAndAudits() {
        job(JobPhase.COMPLETED);
        var item = item(OldAttachmentCleanupState.CLEANUP_FAILED, TargetCleanupState.NONE);
        var old = attachment("old-1", true, false);

        var detail = service.forceFinalize("job-1", "item-1",
            request(true, "handler delete keeps failing", "OLD_ATTACHMENT"), "admin").block();

        assertThat(detail).isNotNull();
        assertThat(old.getMetadata().getFinalizers()).isEmpty();
        verify(client).delete(old);
        assertThat(attachments).doesNotContainKey("old-1");
        assertThat(item.getStatus().getOldAttachmentCleanupState())
            .isEqualTo(OldAttachmentCleanupState.FORCE_REMOVED);
        assertThat(item.getStatus().getOldAttachmentCleanupError()).isNull();
        assertThat(item.getStatus().getForceFinalizedBy()).isEqualTo("admin");
        assertThat(item.getStatus().getForceFinalizedAt()).isNotNull();
        assertThat(item.getStatus().getForceFinalizeReason())
            .isEqualTo("handler delete keeps failing");
        assertThat(item.getStatus().getForceFinalizeTarget())
            .isEqualTo(ForceFinalizeTarget.OLD_ATTACHMENT);
    }

    @Test
    void terminatingNewAttachmentIsRemovedEvenInNonFailureState() {
        job(JobPhase.ROLLED_BACK);
        var item = item(OldAttachmentCleanupState.KEPT, TargetCleanupState.PENDING);
        var newAttachment = attachment("new-1", true, true);

        service.forceFinalize("job-1", "item-1",
            request(true, "stuck terminating", "NEW_ATTACHMENT"), "admin").block();

        assertThat(newAttachment.getMetadata().getFinalizers()).isEmpty();
        verify(client, never()).delete(newAttachment);
        assertThat(item.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.FORCE_REMOVED);
        assertThat(item.getStatus().getTargetCleanupError()).isNull();
        assertThat(item.getStatus().getForceFinalizeTarget())
            .isEqualTo(ForceFinalizeTarget.NEW_ATTACHMENT);
    }
}
