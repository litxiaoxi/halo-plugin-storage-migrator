package cn.litx.storagemigrator.rollback;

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
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.SourceCheckStatus;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.web.MigrationException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class RollbackWarningServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private AttachmentAccessor attachmentAccessor;
    private RollbackWarningService service;

    private final AtomicReference<MigrationJob> jobRef = new AtomicReference<>();
    private final List<MigrationItem> items = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        attachmentAccessor = mock(AttachmentAccessor.class);
        service = new RollbackWarningService(client, extensionOps, attachmentAccessor);

        when(client.fetch(eq(MigrationJob.class), anyString()))
            .thenAnswer(invocation -> Mono.justOrEmpty(jobRef.get()));
        when(extensionOps.listItems(anyString()))
            .thenAnswer(invocation -> Mono.just(new ArrayList<>(items)));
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

    private static Attachment attachment(String name, String policy, String displayName,
        String permalink) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setPolicyName(policy);
        spec.setDisplayName(displayName);
        spec.setGroupName("default");
        spec.setOwnerName("admin");
        spec.setMediaType("image/png");
        spec.setSize(100L);
        spec.setTags(java.util.Set.of("blog"));
        attachment.setSpec(spec);
        var status = new Attachment.AttachmentStatus();
        status.setPermalink(permalink);
        status.setThumbnails(Map.of("S", permalink + ".s"));
        attachment.setStatus(status);
        return attachment;
    }

    private static SourceSnapshot snapshot(String displayName, String permalink) {
        return new SourceSnapshot(displayName, "default", "admin", "image/png", 100L,
            List.of("blog"), permalink, Map.of("S", permalink + ".s"));
    }

    private MigrationItem item(String name, String attachmentName, UploadState state,
        SourceSnapshot snapshot) {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName(name);
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName(attachmentName);
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(state);
        items.add(item);
        return item;
    }

    @Test
    void previewRejectsMissingJobAndDisallowedPhases() {
        assertThatThrownBy(() -> service.preview("job-1").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code())
                .isEqualTo("migration.job.notFound"));

        for (var phase : List.of(JobPhase.ROLLING_BACK, JobPhase.ROLLBACK_AWAITING_CHOICE,
            JobPhase.ROLLBACK_CLEANING, JobPhase.CLEANING, JobPhase.COMPLETED,
            JobPhase.CANCELLED, JobPhase.ABORTED, JobPhase.ROLLED_BACK)) {
            job(phase);
            assertThatThrownBy(() -> service.preview("job-1").block())
                .isInstanceOf(MigrationException.class)
                .satisfies(error -> assertThat(((MigrationException) error).code())
                    .isEqualTo("migration.job.invalidState"));
        }
    }

    @Test
    void previewReportsOkMissingAndChangedWithoutWriting() {
        job(JobPhase.AWAITING_CONFIRM);
        item("item-ok", "old-ok", UploadState.TRANSFERRED,
            snapshot("ok.png", "/upload/ok.png"));
        item("item-missing", "old-missing", UploadState.TRANSFERRED,
            snapshot("missing.png", "/upload/missing.png"));
        item("item-changed", "old-changed", UploadState.TRANSFERRED,
            snapshot("expected.png", "/upload/changed.png"));
        item("item-pending", "old-pending", UploadState.PENDING,
            snapshot("pending.png", "/upload/pending.png"));

        when(attachmentAccessor.find("old-ok")).thenReturn(Mono.just(Optional.of(
            attachment("old-ok", "source", "ok.png", "/upload/ok.png"))));
        when(attachmentAccessor.find("old-missing")).thenReturn(Mono.just(Optional.empty()));
        when(attachmentAccessor.find("old-changed")).thenReturn(Mono.just(Optional.of(
            attachment("old-changed", "source", "renamed.png", "/upload/changed.png"))));
        when(attachmentAccessor.find("old-pending")).thenReturn(Mono.just(Optional.of(
            attachment("old-pending", "source", "pending.png", "/upload/pending.png"))));

        var result = service.preview("job-1").block();

        assertThat(result.getCheckedAt()).isNotBlank();
        assertThat(result.getSourceChecks()).hasSize(3);
        assertThat(result.getSourceChecks())
            .extracting(c -> c.getItemName(), c -> c.getStatus())
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("item-ok", SourceCheckStatus.OK),
                org.assertj.core.groups.Tuple.tuple("item-missing", SourceCheckStatus.MISSING),
                org.assertj.core.groups.Tuple.tuple("item-changed", SourceCheckStatus.CHANGED));
        assertThat(result.getWarnings()).hasSize(2);
        assertThat(result.getWarnings()).extracting(w -> w.getItemName(), w -> w.getStatus())
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("item-missing", SourceCheckStatus.MISSING),
                org.assertj.core.groups.Tuple.tuple("item-changed", SourceCheckStatus.CHANGED));
        var changed = result.getWarnings().get(1);
        assertThat(changed.getChangedFields()).containsExactly("displayName");
        var missing = result.getWarnings().get(0);
        assertThat(missing.getChangedFields()).isEmpty();

        verify(extensionOps, never()).update(any(), anyString(), any(), any());
        verify(client, never()).update(any());
    }

    @Test
    void previewAllowsAllRollbackPhasesAndNoTransferredItemsYieldsEmptyLists() {
        for (var phase : List.of(JobPhase.RUNNING, JobPhase.PAUSED,
            JobPhase.PARTIALLY_FAILED, JobPhase.REWRITING)) {
            job(phase);
            var result = service.preview("job-1").block();
            assertThat(result.getWarnings()).isEmpty();
            assertThat(result.getSourceChecks()).isEmpty();
        }
    }
}
