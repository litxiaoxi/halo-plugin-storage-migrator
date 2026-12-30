package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.config.TransferSettings;
import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.http.LinkCheck;
import cn.litx.storagemigrator.http.Reachability;
import cn.litx.storagemigrator.http.SafeAttachmentHttpClient;
import cn.litx.storagemigrator.http.StreamResult;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.PolicyConstraints;
import cn.litx.storagemigrator.model.SourceCheckStatus;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.TargetPolicySnapshot;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.model.VerifyStatus;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.support.ExternalUrlSupport;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class TransferItemProcessorTest {

    private ReactiveExtensionClient client;
    private AttachmentService attachmentService;
    private AttachmentUrlService urlService;
    private ExternalUrlSupport externalUrlSupport;
    private SafeAttachmentHttpClient safeHttpClient;
    private UrlLedgerService ledgerService;
    private AttachmentCleanupService cleanupService;
    private ExtensionOps extensionOps;
    private TransferProgressService progressService;
    private JobPauseCoordinator pauseCoordinator;
    private TransferItemProcessor processor;

    private final AtomicReference<MigrationItem> itemRef = new AtomicReference<>();
    private final AtomicReference<String> uploadedFilename = new AtomicReference<>();
    private final AtomicReference<String> uploadedUser = new AtomicReference<>();
    private final AtomicReference<String> uploadedGroup = new AtomicReference<>();
    private final AtomicReference<MediaType> uploadedMediaType = new AtomicReference<>();
    private final AtomicReference<Attachment> uploadedAttachment = new AtomicReference<>();
    private final AtomicReference<AttachmentMigrationState.Generation> ledgerGeneration =
        new AtomicReference<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        attachmentService = mock(AttachmentService.class);
        urlService = mock(AttachmentUrlService.class);
        externalUrlSupport = mock(ExternalUrlSupport.class);
        safeHttpClient = mock(SafeAttachmentHttpClient.class);
        ledgerService = mock(UrlLedgerService.class);
        cleanupService = mock(AttachmentCleanupService.class);
        extensionOps = mock(ExtensionOps.class);
        progressService = mock(TransferProgressService.class);
        when(progressService.countBytes(any(), any(), any()))
            .thenAnswer(invocation -> invocation.getArgument(2));
        pauseCoordinator = new JobPauseCoordinator();
        processor = new TransferItemProcessor(client, attachmentService, urlService,
            externalUrlSupport, safeHttpClient, ledgerService, cleanupService, extensionOps,
            progressService, pauseCoordinator);

        itemRef.set(item());
        when(client.fetch(MigrationItem.class, "item-1"))
            .thenAnswer(invocation -> Mono.just(itemRef.get()));
        when(client.update(any(MigrationItem.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(extensionOps.update(eq(MigrationItem.class), eq("item-1"), any(), any()))
            .thenAnswer(invocation -> {
                Consumer<MigrationItem> mutation = invocation.getArgument(2);
                mutation.accept(itemRef.get());
                return Mono.just(itemRef.get());
            });
        when(externalUrlSupport.resolveAbsolute(anyString())).thenAnswer(invocation -> {
            var url = (String) invocation.getArgument(0);
            if (url.startsWith("http")) {
                return Optional.of(url);
            }
            return Optional.of("http://site.test" + (url.startsWith("/") ? url : "/" + url));
        });
    }

    private static MigrationJob job() {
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
        spec.setTargetPolicySnapshot(new TargetPolicySnapshot("cm", 1L, 1L,
            new PolicyConstraints(1000L, null, null)));
        spec.setCreatedBy("operator");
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
        var snapshot = new SourceSnapshot();
        snapshot.setDisplayName("a.txt");
        snapshot.setGroupName("default");
        snapshot.setOwnerName("alice");
        snapshot.setMediaType("text/plain");
        snapshot.setSize(5L);
        snapshot.setTags(List.of("blog"));
        snapshot.setPermalink("/upload/a.txt");
        snapshot.setThumbnails(Map.of());
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(UploadState.PENDING);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        status.setBytesTransferred(0L);
        status.setTotalBytes(5L);
        return item;
    }

    private static Attachment oldAttachment() {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName("old-1");
        var annotations = new LinkedHashMap<String, String>();
        annotations.put("business", "keep-out");
        metadata.setAnnotations(annotations);
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setDisplayName("a.txt");
        spec.setGroupName("default");
        spec.setOwnerName("alice");
        spec.setPolicyName("source");
        spec.setMediaType("text/plain");
        spec.setSize(5L);
        spec.setTags(Set.of("blog"));
        attachment.setSpec(spec);
        var status = new Attachment.AttachmentStatus();
        status.setPermalink("/upload/a.txt");
        status.setThumbnails(Map.of());
        attachment.setStatus(status);
        return attachment;
    }

    private static Attachment newAttachment() {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName("new-1");
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setDisplayName("a.txt");
        spec.setPolicyName("target");
        attachment.setSpec(spec);
        var status = new Attachment.AttachmentStatus();
        status.setPermalink("/upload/new-1.txt");
        status.setThumbnails(Map.of("L", "/upload/thumb.png"));
        attachment.setStatus(status);
        return attachment;
    }

    private static DataBuffer buffer(String value) {
        return new DefaultDataBufferFactory().wrap(value.getBytes(StandardCharsets.UTF_8));
    }

    private void stubHappyUpload() {
        var old = oldAttachment();
        when(client.fetch(Attachment.class, "old-1")).thenReturn(Mono.just(old));
        when(urlService.resolvePermalink(old)).thenReturn(Mono.just("/upload/a.txt"));
        when(safeHttpClient.openStream(eq("http://site.test/upload/a.txt"), anyLong(),
            any(Duration.class), any(Duration.class)))
            .thenReturn(Mono.just(new StreamResult(200, "text/plain", 5L,
                Flux.just(buffer("hello")))));
        when(client.fetch(run.halo.app.core.extension.attachment.Group.class, "default"))
            .thenReturn(Mono.empty());
        when(attachmentService.upload(anyString(), eq("target"), nullable(String.class),
            any(FilePart.class), any(Consumer.class)))
            .thenAnswer(invocation -> {
                uploadedUser.set(invocation.getArgument(0));
                uploadedGroup.set(invocation.getArgument(2));
                FilePart part = invocation.getArgument(3);
                Consumer<Attachment> beforeCreating = invocation.getArgument(4);
                uploadedFilename.set(part.filename());
                uploadedMediaType.set(part.headers().getContentType());
                var created = newAttachment();
                beforeCreating.accept(created);
                uploadedAttachment.set(created);
                return Mono.just(created);
            });
        when(client.fetch(Attachment.class, "new-1"))
            .thenReturn(Mono.just(newAttachment()));
        when(safeHttpClient.checkLink("http://site.test/upload/new-1.txt"))
            .thenReturn(Mono.just(new LinkCheck(Reachability.REACHABLE, 200, null,
                "text/plain", 5L)));
        when(ledgerService.appendGeneration(eq("old-1"), any()))
            .thenAnswer(invocation -> {
                ledgerGeneration.set(invocation.getArgument(1));
                return Mono.just(new AttachmentMigrationState());
            });
        when(cleanupService.cleanupNewAttachmentChecked("target", "new-1"))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.CLEANED, null)));
    }

    @Test
    void handlerGeneratedDisplayNameIsPreserved() {
        stubHappyUpload();
        when(attachmentService.upload(anyString(), eq("target"), nullable(String.class),
            any(FilePart.class), any(Consumer.class)))
            .thenAnswer(invocation -> {
                Consumer<Attachment> beforeCreating = invocation.getArgument(4);
                var created = newAttachment();
                created.getSpec().setDisplayName("zccabmxo.txt");
                beforeCreating.accept(created);
                uploadedAttachment.set(created);
                return Mono.just(created);
            });
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        assertThat(uploadedAttachment.get().getSpec().getDisplayName())
            .isEqualTo("zccabmxo.txt");
    }

    @Test
    void blankHandlerDisplayNameFallsBackToSourceDisplayName() {
        stubHappyUpload();
        when(attachmentService.upload(anyString(), eq("target"), nullable(String.class),
            any(FilePart.class), any(Consumer.class)))
            .thenAnswer(invocation -> {
                Consumer<Attachment> beforeCreating = invocation.getArgument(4);
                var created = newAttachment();
                created.getSpec().setDisplayName(null);
                beforeCreating.accept(created);
                uploadedAttachment.set(created);
                return Mono.just(created);
            });
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        assertThat(uploadedAttachment.get().getSpec().getDisplayName()).isEqualTo("a.txt");
    }

    @Test
    void unrenamedHandlerFilenameDoesNotReplaceOriginalDisplayName() {
        stubHappyUpload();
        var originalDisplayName = "2024:01:01 封面#1.txt";
        itemRef.get().getSpec().getSourceSnapshot().setDisplayName(originalDisplayName);
        var old = oldAttachment();
        old.getSpec().setDisplayName(originalDisplayName);
        when(client.fetch(Attachment.class, "old-1")).thenReturn(Mono.just(old));
        when(urlService.resolvePermalink(old)).thenReturn(Mono.just("/upload/a.txt"));
        when(attachmentService.upload(anyString(), eq("target"), nullable(String.class),
            any(FilePart.class), any(Consumer.class)))
            .thenAnswer(invocation -> {
                FilePart part = invocation.getArgument(3);
                Consumer<Attachment> beforeCreating = invocation.getArgument(4);
                var created = newAttachment();
                uploadedFilename.set(part.filename());
                // Without a policy rename rule the handler copies the upload filename.
                created.getSpec().setDisplayName(part.filename());
                beforeCreating.accept(created);
                uploadedAttachment.set(created);
                return Mono.just(created);
            });
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        assertThat(uploadedFilename.get()).isEqualTo("2024_01_01 封面_1.txt");
        assertThat(uploadedAttachment.get().getSpec().getDisplayName())
            .isEqualTo(originalDisplayName);
    }

    @Test
    void uploadedFilePartContentCanBeSubscribedRepeatedly() {
        stubHappyUpload();
        var validations = new java.util.concurrent.atomic.AtomicInteger();
        var writes = new java.util.concurrent.atomic.AtomicInteger();
        when(attachmentService.upload(anyString(), eq("target"), nullable(String.class),
            any(FilePart.class), any(Consumer.class)))
            .thenAnswer(invocation -> {
                FilePart part = invocation.getArgument(3);
                // Simulates Halo's local handler: validation reads first, write reads again.
                assertThat(readContent(part)).isEqualTo("hello");
                validations.incrementAndGet();
                assertThat(readContent(part)).isEqualTo("hello");
                writes.incrementAndGet();
                Consumer<Attachment> beforeCreating = invocation.getArgument(4);
                var created = newAttachment();
                beforeCreating.accept(created);
                uploadedAttachment.set(created);
                return Mono.just(created);
            });
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        assertThat(validations).hasValue(1);
        assertThat(writes).hasValue(1);
        assertThat(itemRef.get().getStatus().getUploadState())
            .isEqualTo(UploadState.TRANSFERRED);
    }

    private static String readContent(FilePart part) {
        return part.content().map(buffer -> {
            var text = buffer.toString(StandardCharsets.UTF_8);
            org.springframework.core.io.buffer.DataBufferUtils.release(buffer);
            return text;
        }).collectList().block().stream().reduce("", String::concat);
    }

    @Test
    void transfersSuccessfullyWithAnnotationsAndLedgerNode() {
        stubHappyUpload();
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.TRANSFERRED);
        assertThat(item.getStatus().getVerifyStatus()).isEqualTo(VerifyStatus.VERIFIED);
        assertThat(item.getStatus().getVerifyError()).isNull();
        assertThat(item.getStatus().getNewAttachmentName()).isEqualTo("new-1");
        assertThat(item.getStatus().getNewPermalink()).isEqualTo("/upload/new-1.txt");
        assertThat(item.getStatus().getNewThumbnails()).containsEntry("L", "/upload/thumb.png");
        assertThat(item.getStatus().getBytesTransferred()).isEqualTo(5L);
        assertThat(item.getStatus().getSourceCheck().getStatus())
            .isEqualTo(SourceCheckStatus.OK);
        assertThat(item.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.NONE);

        assertThat(uploadedFilename.get()).isEqualTo("a.txt");
        assertThat(uploadedUser.get()).isEqualTo("alice");
        assertThat(uploadedGroup.get()).isNull();
        assertThat(uploadedMediaType.get()).isEqualTo(MediaType.TEXT_PLAIN);
        var created = uploadedAttachment.get();
        assertThat(created.getSpec().getDisplayName()).isEqualTo("a.txt");
        assertThat(created.getSpec().getTags()).containsExactly("blog");
        var annotations = created.getMetadata().getAnnotations();
        assertThat(annotations)
            .containsEntry("storage-migrator.litx.cn/migrated-from", "old-1")
            .containsEntry("storage-migrator.litx.cn/lineage", "old-1")
            .containsEntry("storage-migrator.litx.cn/migration-job", "job-1")
            .doesNotContainKey("business");

        var generation = ledgerGeneration.get();
        assertThat(generation).isNotNull();
        assertThat(generation.getJobName()).isEqualTo("job-1");
        assertThat(generation.getSourceAttachmentName()).isEqualTo("old-1");
        assertThat(generation.getAttachmentName()).isEqualTo("new-1");
        assertThat(generation.getPolicyName()).isEqualTo("target");
        assertThat(generation.getSourcePolicyName()).isEqualTo("source");
        assertThat(generation.getPermalink()).isEqualTo("/upload/new-1.txt");
        assertThat(generation.getSourcePermalink()).isEqualTo("/upload/a.txt");
        assertThat(generation.getCreatedAt()).isNotNull();
        verify(cleanupService, never()).cleanupNewAttachmentChecked(anyString(), anyString());
    }

    @Test
    void resolvesNewPermalinkFromEncodedUriAnnotationForHashFilename() {
        stubHappyUpload();
        var broken = newAttachment();
        broken.getStatus().setPermalink("/upload/a#b.txt");
        var annotations = new LinkedHashMap<String, String>();
        annotations.put("storage.halo.run/uri", "/upload/a%23b.txt");
        broken.getMetadata().setAnnotations(annotations);
        when(client.fetch(Attachment.class, "new-1")).thenReturn(Mono.just(broken));
        when(safeHttpClient.checkLink("http://site.test/upload/a%23b.txt"))
            .thenReturn(Mono.just(new LinkCheck(Reachability.REACHABLE, 200, null,
                "text/plain", 5L)));

        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.TRANSFERRED);
        assertThat(item.getStatus().getNewPermalink()).isEqualTo("/upload/a%23b.txt");
        assertThat(item.getStatus().getVerifyStatus()).isEqualTo(VerifyStatus.VERIFIED);
        assertThat(ledgerGeneration.get().getPermalink()).isEqualTo("/upload/a%23b.txt");
    }

    @Test
    void unverifiableNewLinkStillCountsAsTransferred() {
        stubHappyUpload();
        when(safeHttpClient.checkLink("http://site.test/upload/new-1.txt"))
            .thenReturn(Mono.just(new LinkCheck(Reachability.UNVERIFIABLE, 403, "http_403",
                null, null)));
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.TRANSFERRED);
        assertThat(item.getStatus().getVerifyStatus()).isEqualTo(VerifyStatus.UNVERIFIABLE);
        assertThat(item.getStatus().getVerifyError()).contains("http_403");
        assertThat(ledgerGeneration.get()).isNotNull();
    }

    @Test
    void verifyFailureCleansUpNewAttachmentAndFailsItem() {
        stubHappyUpload();
        when(safeHttpClient.checkLink("http://site.test/upload/new-1.txt"))
            .thenReturn(Mono.just(new LinkCheck(Reachability.UNREACHABLE, 404, "http_404",
                null, null)));
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getError().getCode())
            .isEqualTo(TransferItemProcessor.VERIFY_FAILED);
        assertThat(item.getStatus().getError().getMessage()).contains("http_404");
        assertThat(item.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
        assertThat(item.getStatus().getVerifyStatus()).isNull();
        assertThat(ledgerGeneration.get()).isNull();
        verify(cleanupService).cleanupNewAttachmentChecked("target", "new-1");
    }

    @Test
    void uploadPersistFailureCleansUpNewAttachmentInsteadOfLeavingOrphan() {
        stubHappyUpload();
        var uploadingUpdates = new java.util.concurrent.atomic.AtomicInteger();
        when(extensionOps.update(eq(MigrationItem.class), eq("item-1"), any(), any()))
            .thenAnswer(invocation -> {
                Consumer<MigrationItem> mutation = invocation.getArgument(2);
                var current = itemRef.get();
                var state = current.getStatus() == null
                    ? null : current.getStatus().getUploadState();
                // The second update while UPLOADING is the post-upload persist.
                if (state == UploadState.UPLOADING && uploadingUpdates.incrementAndGet() == 2) {
                    return Mono.error(new IllegalStateException("persist failed"));
                }
                mutation.accept(current);
                return Mono.just(current);
            });

        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getError().getCode())
            .isEqualTo(TransferItemProcessor.UPLOAD_FAILED);
        assertThat(item.getStatus().getNewAttachmentName()).isEqualTo("new-1");
        assertThat(item.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.CLEANED);
        verify(cleanupService).cleanupNewAttachmentChecked("target", "new-1");
    }

    @Test
    void cleanupFailureOnVerifyFailureIsRecorded() {
        stubHappyUpload();
        when(safeHttpClient.checkLink("http://site.test/upload/new-1.txt"))
            .thenReturn(Mono.just(new LinkCheck(Reachability.UNREACHABLE, 410, "http_410",
                null, null)));
        when(cleanupService.cleanupNewAttachmentChecked("target", "new-1"))
            .thenReturn(Mono.just(new AttachmentCleanupService.CleanupResult(
                TargetCleanupState.FAILED, AttachmentCleanupService.TARGET_POLICY_MISSING)));
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getTargetCleanupState())
            .isEqualTo(TargetCleanupState.FAILED);
        assertThat(item.getStatus().getTargetCleanupError())
            .isEqualTo(AttachmentCleanupService.TARGET_POLICY_MISSING);
    }

    @Test
    void missingSourceAttachmentFailsWithSourceSnapshotCheck() {
        when(client.fetch(Attachment.class, "old-1")).thenReturn(Mono.empty());
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getError().getCode())
            .isEqualTo(TransferItemProcessor.SOURCE_ATTACHMENT_MISSING);
        assertThat(item.getStatus().getSourceCheck().getStatus())
            .isEqualTo(SourceCheckStatus.MISSING);
        verify(attachmentService, never()).upload(anyString(), anyString(), nullable(String.class),
            any(FilePart.class), any());
    }

    @Test
    void changedSourceAttachmentFailsWithChangedFields() {
        var changed = oldAttachment();
        changed.getSpec().setDisplayName("renamed.txt");
        when(client.fetch(Attachment.class, "old-1")).thenReturn(Mono.just(changed));
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getError().getCode())
            .isEqualTo(TransferItemProcessor.SOURCE_CHANGED);
        assertThat(item.getStatus().getSourceCheck().getStatus())
            .isEqualTo(SourceCheckStatus.CHANGED);
        assertThat(item.getStatus().getSourceCheck().getChangedFields())
            .contains("displayName");
    }

    @Test
    void unresolvedSourceUrlFails() {
        var old = oldAttachment();
        when(client.fetch(Attachment.class, "old-1")).thenReturn(Mono.just(old));
        when(urlService.resolvePermalink(old)).thenReturn(Mono.empty());
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getError().getCode())
            .isEqualTo(TransferItemProcessor.SOURCE_URL_UNRESOLVED);
        assertThat(item.getStatus().getSourceCheck().getStatus())
            .isEqualTo(SourceCheckStatus.OK);
    }

    @Test
    void sourceHttpErrorFailsWithUploadFailed() {
        var old = oldAttachment();
        when(client.fetch(Attachment.class, "old-1")).thenReturn(Mono.just(old));
        when(urlService.resolvePermalink(old)).thenReturn(Mono.just("/upload/a.txt"));
        when(safeHttpClient.openStream(eq("http://site.test/upload/a.txt"), anyLong(),
            any(Duration.class), any(Duration.class)))
            .thenReturn(Mono.just(new StreamResult(404, null, null, Flux.empty())));
        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getError().getCode())
            .isEqualTo(TransferItemProcessor.UPLOAD_FAILED);
        assertThat(item.getStatus().getError().getMessage()).contains("404");
    }

    @Test
    void stopRequestedAbortsUploadBeforeItStarts() {
        var old = oldAttachment();
        when(client.fetch(Attachment.class, "old-1")).thenReturn(Mono.just(old));
        when(urlService.resolvePermalink(old)).thenReturn(Mono.just("/upload/a.txt"));
        when(safeHttpClient.openStream(eq("http://site.test/upload/a.txt"), anyLong(),
            any(Duration.class), any(Duration.class))).thenReturn(Mono.never());
        pauseCoordinator.markStopRequested("job-1");

        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.FAILED);
        assertThat(item.getStatus().getError().getCode())
            .isEqualTo(TransferItemProcessor.UPLOAD_FAILED);
        assertThat(item.getStatus().getError().getMessage()).contains("取消");
        verify(attachmentService, never()).upload(anyString(), anyString(), nullable(String.class),
            any(FilePart.class), any());
    }

    @Test
    void adoptAndVerifyClaimsExistingNewAttachmentAndRecordsLedger() {
        itemRef.set(item());
        itemRef.get().getStatus().setUploadState(UploadState.UPLOADING);
        stubHappyUpload();
        var adopted = newAttachment();

        Boolean transferred = processor.adoptAndVerify(job(), "item-1", adopted).block();

        assertThat(transferred).isTrue();
        var item = itemRef.get();
        assertThat(item.getStatus().getUploadState()).isEqualTo(UploadState.TRANSFERRED);
        assertThat(item.getStatus().getNewAttachmentName()).isEqualTo("new-1");
        assertThat(item.getStatus().getNewPermalink()).isEqualTo("/upload/new-1.txt");
        assertThat(item.getStatus().getNewThumbnails()).containsEntry("L", "/upload/thumb.png");
        assertThat(item.getStatus().getVerifyStatus()).isEqualTo(VerifyStatus.VERIFIED);
        assertThat(item.getStatus().getError()).isNull();
        var generation = ledgerGeneration.get();
        assertThat(generation).isNotNull();
        assertThat(generation.getJobName()).isEqualTo("job-1");
        assertThat(generation.getSourceAttachmentName()).isEqualTo("old-1");
        assertThat(generation.getAttachmentName()).isEqualTo("new-1");
        assertThat(generation.getPermalink()).isEqualTo("/upload/new-1.txt");
        verify(attachmentService, never()).upload(anyString(), anyString(), nullable(String.class),
            any(FilePart.class), any());
    }

    @Test
    void processSkipsItemThatIsNoLongerPending() {
        stubHappyUpload();
        itemRef.get().getStatus().setUploadState(UploadState.UPLOADING);

        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        assertThat(itemRef.get().getStatus().getUploadState()).isEqualTo(UploadState.UPLOADING);
        verify(attachmentService, never()).upload(anyString(), anyString(), nullable(String.class),
            any(FilePart.class), any());
    }

    @Test
    void processSkipsItemWhenClaimLosesOptimisticRace() {
        stubHappyUpload();
        var claimedByOther = item();
        claimedByOther.getStatus().setUploadState(UploadState.UPLOADING);
        when(client.update(any(MigrationItem.class))).thenAnswer(invocation -> {
            itemRef.set(claimedByOther);
            return Mono.error(new OptimisticLockingFailureException());
        });

        processor.process(job(), "item-1", TransferSettings.defaults(),
            new JobRateLimiter(0)).block();

        assertThat(itemRef.get().getStatus().getUploadState()).isEqualTo(UploadState.UPLOADING);
        verify(attachmentService, never()).upload(anyString(), anyString(), nullable(String.class),
            any(FilePart.class), any());
    }

    private static final class OptimisticLockingFailureException extends RuntimeException {
    }
}
