package cn.litx.storagemigrator.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.MigrationLock;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.LockPurpose;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.OldAttachmentDisposition;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.SourceCheck;
import cn.litx.storagemigrator.model.SourceCheckStatus;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.model.VerifyStatus;
import cn.litx.storagemigrator.scan.AttachmentLineageService;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.web.MigrationException;
import cn.litx.storagemigrator.web.PageParams;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class JobQueryServiceTest {

    private ReactiveExtensionClient client;
    private ExtensionOps extensionOps;
    private AttachmentUrlService urlService;
    private AttachmentLineageService lineageService;
    private MigrationLockService lockService;
    private AttachmentAccessor attachmentAccessor;
    private TransferProgressService progressService;
    private JobQueryService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        extensionOps = mock(ExtensionOps.class);
        urlService = mock(AttachmentUrlService.class);
        lineageService = mock(AttachmentLineageService.class);
        lockService = mock(MigrationLockService.class);
        attachmentAccessor = mock(AttachmentAccessor.class);
        progressService = mock(TransferProgressService.class);
        service = new JobQueryService(client, extensionOps, urlService, lineageService,
            lockService, attachmentAccessor, progressService);
        when(urlService.listAllAttachments()).thenReturn(Mono.just(List.of()));
        when(lockService.findLock()).thenReturn(Mono.just(Optional.empty()));
        when(attachmentAccessor.listForJob(any(), any())).thenReturn(Flux.empty());
    }

    private static MigrationJob job(String name, JobPhase phase, Instant created) {
        var job = new MigrationJob();
        var metadata = new Metadata();
        metadata.setName(name);
        metadata.setCreationTimestamp(created);
        job.setMetadata(metadata);
        var spec = job.ensureSpec();
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        spec.setAttachmentNames(List.of("old-1"));
        var options = new MigrationJob.Spec.Options();
        options.setRewriteReferences(false);
        spec.setOptions(options);
        spec.setCreatedBy("admin");
        var status = job.ensureStatus();
        status.setPhase(phase);
        status.setStartedAt(created);
        status.setPauseRequested(false);
        return job;
    }

    private static MigrationItem item(String name, String attachmentName, UploadState state) {
        var item = new MigrationItem();
        var metadata = new Metadata();
        metadata.setName(name);
        item.setMetadata(metadata);
        var spec = item.ensureSpec();
        spec.setJobName("job-1");
        spec.setAttachmentName(attachmentName);
        spec.setSourcePolicyName("source");
        spec.setTargetPolicyName("target");
        var snapshot = new SourceSnapshot();
        snapshot.setDisplayName("cover.png");
        snapshot.setSize(100L);
        spec.setSourceSnapshot(snapshot);
        var status = item.ensureStatus();
        status.setUploadState(state);
        status.setTargetCleanupState(TargetCleanupState.NONE);
        status.setOldAttachmentCleanupState(OldAttachmentCleanupState.KEPT);
        return item;
    }

    private static RewriteItem rewriteItem(String name, RewriteItemState state,
        String fieldPath) {
        var rewrite = new RewriteItem();
        var metadata = new Metadata();
        metadata.setName(name);
        rewrite.setMetadata(metadata);
        var spec = rewrite.ensureSpec();
        spec.setJobName("job-1");
        spec.setGroup("content.halo.run");
        spec.setVersion("v1alpha1");
        spec.setKind("Post");
        spec.setName("post-" + name);
        spec.setAffectedAttachmentNames(List.of("old-1"));
        var status = rewrite.ensureStatus();
        status.setState(state);
        status.setReplacedCount(1);
        if (fieldPath != null) {
            var field = new RewriteItem.RewriteField();
            field.setPath(fieldPath);
            field.setReplacements(1);
            field.setAttachmentNames(List.of("old-1"));
            status.setFields(List.of(field));
        }
        return rewrite;
    }

    private static MigrationLock lock(String jobName, LockPurpose purpose) {
        var lock = new MigrationLock();
        var metadata = new Metadata();
        metadata.setName(MigrationConstants.LOCK_NAME);
        lock.setMetadata(metadata);
        var spec = lock.ensureSpec();
        spec.setActiveJobName(jobName);
        spec.setPurpose(purpose);
        spec.setCreatedAt(Instant.parse("2026-01-01T00:00:00Z"));
        spec.setCreatedBy("admin");
        return lock;
    }

    @Test
    void detailAssemblesSummaryItemsAuditAndActiveLock() {
        var created = Instant.parse("2026-01-01T00:00:00Z");
        var job = job("job-1", JobPhase.PARTIALLY_FAILED, created);
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        var itemA = item("item-a", "old-1", UploadState.TRANSFERRED);
        itemA.getStatus().setNewAttachmentName("new-1");
        itemA.getStatus().setNewPermalink("/upload/new-1.png");
        itemA.getStatus().setNewThumbnails(Map.of("L", "/upload/thumb.png"));
        itemA.getStatus().setVerifyStatus(VerifyStatus.VERIFIED);
        itemA.getStatus().setBytesTransferred(100L);
        itemA.getStatus().setTotalBytes(100L);
        itemA.getStatus().setSourceCheck(new SourceCheck(created,
            SourceCheckStatus.OK, List.of()));
        var itemB = item("item-b", "old-2", UploadState.FAILED);
        itemB.getStatus().setError(ErrorInfo.of("UPLOAD_FAILED", "boom"));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(itemB, itemA)));
        var rewrite = new RewriteItem();
        var rewriteMetadata = new Metadata();
        rewriteMetadata.setName("rewrite-1");
        rewrite.setMetadata(rewriteMetadata);
        var rewriteSpec = rewrite.ensureSpec();
        rewriteSpec.setJobName("job-1");
        rewriteSpec.setGroup("content.halo.run");
        rewriteSpec.setVersion("v1alpha1");
        rewriteSpec.setKind("Post");
        rewriteSpec.setName("post-1");
        rewriteSpec.setAffectedAttachmentNames(List.of("old-1"));
        var rewriteStatus = rewrite.ensureStatus();
        rewriteStatus.setState(RewriteItemState.REWRITTEN);
        rewriteStatus.setReplacedCount(2);
        var field = new RewriteItem.RewriteField();
        field.setPath("/spec/cover");
        field.setReplacements(2);
        field.setAttachmentNames(List.of("old-1"));
        field.setBeforeHash("a".repeat(64));
        field.setAfterHash("b".repeat(64));
        rewriteStatus.setFields(List.of(field));
        when(extensionOps.listRewriteItems("job-1")).thenReturn(Mono.just(List.of(rewrite)));
        when(lockService.findLock()).thenReturn(Mono.just(Optional.of(lock("job-1",
            LockPurpose.MIGRATION))));

        var detail = service.detail("job-1").block();
        assertThat(detail).isNotNull();
        assertThat(detail.getName()).isEqualTo("job-1");
        assertThat(detail.getSourcePolicyName()).isEqualTo("source");
        assertThat(detail.getTargetPolicyName()).isEqualTo("target");
        assertThat(detail.getRewriteReferences()).isFalse();
        assertThat(detail.getPhase()).isEqualTo(JobPhase.PARTIALLY_FAILED);
        assertThat(detail.getAttachmentCount()).isEqualTo(2);
        assertThat(detail.getTransferredCount()).isEqualTo(1);
        assertThat(detail.getFailedCount()).isEqualTo(1);
        assertThat(detail.getAbandonedCount()).isZero();
        assertThat(detail.getRewriteItemCount()).isEqualTo(1);
        assertThat(detail.getRewrittenCount()).isEqualTo(1);
        assertThat(detail.getItems()).extracting(i -> i.getName())
            .containsExactly("item-a", "item-b");
        var first = detail.getItems().get(0);
        assertThat(first.getUploadState()).isEqualTo(UploadState.TRANSFERRED);
        assertThat(first.getNewAttachmentName()).isEqualTo("new-1");
        assertThat(first.getVerifyStatus()).isEqualTo(VerifyStatus.VERIFIED);
        assertThat(first.getSourceCheck().getStatus()).isEqualTo(SourceCheckStatus.OK);
        assertThat(detail.getItems().get(1).getError().getCode()).isEqualTo("UPLOAD_FAILED");
        assertThat(detail.getActiveLock()).isNotNull();
        assertThat(detail.getActiveLock().getActiveJobName()).isEqualTo("job-1");
        assertThat(detail.getActiveLock().getPurpose()).isEqualTo(LockPurpose.MIGRATION);
        assertThat(detail.getRollbackWarnings()).isEmpty();
        assertThat(detail.getRewriteItems()).hasSize(1);
        assertThat(detail.getRewriteItems().get(0).getRecord().getKind()).isEqualTo("Post");
        assertThat(detail.getRewriteItems().get(0).getFields()).hasSize(1);
        assertThat(detail.getRewriteItems().get(0).getFields().get(0).getPath())
            .isEqualTo("/spec/cover");
        assertThat(detail.getRewriteItems().get(0).getFields().get(0).getReplacements())
            .isEqualTo(2);
    }

    @Test
    void detailReturns404WhenJobMissing() {
        when(client.fetch(MigrationJob.class, "missing")).thenReturn(Mono.empty());
        assertThatThrownBy(() -> service.detail("missing").block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.code()).isEqualTo("migration.job.notFound");
                assertThat(migrationError.details()).containsEntry("jobName", "missing");
            });
    }

    @Test
    void detailComputesSameLineageAndHidesForeignLock() {
        var job = job("job-1", JobPhase.RUNNING, Instant.parse("2026-01-01T00:00:00Z"));
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(
            item("item-a", "old-1", UploadState.PENDING))));
        when(extensionOps.listRewriteItems("job-1")).thenReturn(Mono.just(List.of()));
        when(lockService.findLock()).thenReturn(Mono.just(Optional.of(lock("job-other",
            LockPurpose.MIGRATION))));
        var oldAttachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName("old-1");
        oldAttachment.setMetadata(metadata);
        when(urlService.listAllAttachments()).thenReturn(Mono.just(List.of(oldAttachment)));
        var same = new AttachmentLineageService.SameLineageLiveAttachment("old-2", "old-1",
            "target", "/upload/old-2.png");
        when(lineageService.buildCatalog(anyList(), anyList()))
            .thenReturn(Mono.just(new AttachmentLineageService.UrlCatalog(Map.of(),
                List.of(same))));
        var detail = service.detail("job-1").block();
        assertThat(detail.getActiveLock()).isNull();
        assertThat(detail.getSameLineageLiveAttachments()).hasSize(1);
        assertThat(detail.getSameLineageLiveAttachments().get(0).getAttachmentName())
            .isEqualTo("old-2");

        var sameLineageLive = service.sameLineageAttachments("job-1").block();
        assertThat(sameLineageLive).hasSize(1);
        assertThat(sameLineageLive.get(0).getAttachmentName()).isEqualTo("old-2");
    }

    @Test
    void listSortsByCreationDescendingAndPaginates() {
        var older = job("job-old", JobPhase.AWAITING_CONFIRM,
            Instant.parse("2026-01-01T00:00:00Z"));
        var newer = job("job-new", JobPhase.RUNNING, Instant.parse("2026-01-02T00:00:00Z"));
        when(extensionOps.listJobs()).thenReturn(Mono.just(List.of(older, newer)));
        when(extensionOps.listItems(any())).thenReturn(Mono.just(List.of()));

        var page = service.list(new PageParams(1, 1)).block();
        assertThat(page).isNotNull();
        assertThat(page.getTotal()).isEqualTo(2);
        assertThat(page.getItems()).extracting(s -> s.getName()).containsExactly("job-new");
        assertThat(page.hasNext()).isTrue();

        var unpaged = service.list(new PageParams(0, 0)).block();
        assertThat(unpaged.getItems()).extracting(s -> s.getName())
            .containsExactly("job-new", "job-old");
    }

    @Test
    void activeJobReflectsLockState() {
        var inactive = service.activeJob().block();
        assertThat(inactive.isActive()).isFalse();
        assertThat(inactive.getLock()).isNull();
        assertThat(inactive.getJob()).isNull();

        var lockedJob = job("job-1", JobPhase.RUNNING, Instant.parse("2026-01-01T00:00:00Z"));
        when(lockService.findLock()).thenReturn(Mono.just(Optional.of(lock("job-1",
            LockPurpose.MIGRATION))));
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(lockedJob));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(
            item("job-1-i000001", "old-1", UploadState.PENDING))));
        var active = service.activeJob().block();
        assertThat(active.isActive()).isTrue();
        assertThat(active.getLock().getActiveJobName()).isEqualTo("job-1");
        assertThat(active.getJob().getName()).isEqualTo("job-1");
        assertThat(active.getJob().getAttachmentCount()).isEqualTo(1);
    }

    @Test
    void abortedJobWithAnnotatedResidueReportsPendingCleanup() {
        var job = job("job-1", JobPhase.ABORTED, Instant.parse("2026-01-01T00:00:00Z"));
        job.ensureStatus().setOldAttachmentDisposition(OldAttachmentDisposition.KEEP_OLD);
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(
            item("item-a", "old-1", UploadState.PENDING))));
        when(extensionOps.listRewriteItems("job-1")).thenReturn(Mono.just(List.of()));
        var residue = new Attachment();
        var metadata = new Metadata();
        metadata.setName("residue-1");
        metadata.setAnnotations(Map.of(MigrationConstants.ANNOTATION_MIGRATION_JOB, "job-1"));
        residue.setMetadata(metadata);
        when(attachmentAccessor.listForJob("target", "job-1")).thenReturn(Flux.just(residue));

        var detail = service.detail("job-1").block();

        assertThat(detail.isHasPendingCleanup()).isTrue();
    }

    @Test
    void detailWithoutListsUsesPersistedStatusCountersWithoutListingItems() {
        var job = job("job-1", JobPhase.ROLLBACK_AWAITING_CONFLICT,
            Instant.parse("2026-01-01T00:00:00Z"));
        var spec = job.ensureSpec();
        spec.setAttachmentNames(List.of("old-1", "old-2", "old-3"));
        var status = job.ensureStatus();
        status.setAttachmentCount(3);
        status.setTransferredCount(1);
        status.setFailedCount(1);
        status.setAbandonedCount(0);
        status.setInFlightCount(1);
        status.setRewriteItemCount(2);
        status.setRewrittenCount(0);
        status.setFailedRewriteItemCount(0);
        status.setRollbackConflictCount(1);
        status.setExcludedRewriteCount(1);
        status.setOldAttachmentCleanupSummary(
            new java.util.LinkedHashMap<>(Map.of("KEPT", 2, "DELETED", 1)));
        status.setTargetCleanupSummary(Map.of("CLEANED", 1));
        status.setDerivedSchemaVersion(JobStatusCalculator.DERIVED_SCHEMA_VERSION);
        status.setOldAttachmentDisposition(OldAttachmentDisposition.DELETE_OLD);
        status.setNewAttachmentDisposition(
            cn.litx.storagemigrator.model.NewAttachmentDisposition.DELETE_NEW);
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));

        var detail = service.detail("job-1", false).block();

        assertThat(detail).isNotNull();
        assertThat(detail.getItems()).isEmpty();
        assertThat(detail.getRewriteItems()).isEmpty();
        assertThat(detail.getOldAttachmentDisposition())
            .isEqualTo(OldAttachmentDisposition.DELETE_OLD);
        assertThat(detail.getNewAttachmentDisposition())
            .isEqualTo(cn.litx.storagemigrator.model.NewAttachmentDisposition.DELETE_NEW);
        assertThat(detail.getInFlightCount()).isEqualTo(1);
        assertThat(detail.getRollbackConflictCount()).isEqualTo(1);
        assertThat(detail.getExcludedRewriteCount()).isEqualTo(1);
        assertThat(detail.getOldAttachmentCleanupSummary())
            .containsEntry("KEPT", 2)
            .containsEntry("DELETED", 1);
        assertThat(detail.getTargetCleanupSummary()).containsEntry("CLEANED", 1);
        assertThat(detail.getRewriteItemCount()).isEqualTo(2);
        assertThat(detail.getAttachmentCount()).isEqualTo(3);
        verify(extensionOps, never()).listItems(anyString());
        verify(extensionOps, never()).listRewriteItems(anyString());
        verify(urlService, never()).listAllAttachments();
        verify(progressService, never()).find(anyString());
    }

    @Test
    void detailWithoutListsFallsBackToFullPathForLegacyStatus() {
        var job = job("job-1", JobPhase.RUNNING, Instant.parse("2026-01-01T00:00:00Z"));
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(
            item("item-a", "old-1", UploadState.PENDING))));
        when(extensionOps.listRewriteItems("job-1")).thenReturn(Mono.just(List.of()));

        var detail = service.detail("job-1", false).block();

        assertThat(detail).isNotNull();
        assertThat(detail.getAttachmentCount()).isEqualTo(1);
        assertThat(detail.getItems()).isEmpty();
        assertThat(detail.getRewriteItems()).isEmpty();
        verify(extensionOps).listItems("job-1");
        verify(urlService, never()).listAllAttachments();
    }

    @Test
    void detailWithoutListsForAbortedJobKeepsArraysEmpty() {
        var job = job("job-1", JobPhase.ABORTED, Instant.parse("2026-01-01T00:00:00Z"));
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(
            item("item-a", "old-1", UploadState.PENDING))));
        when(extensionOps.listRewriteItems("job-1")).thenReturn(Mono.just(List.of(
            rewriteItem("rewrite-1", RewriteItemState.REWRITTEN, "/spec/cover"))));

        var detail = service.detail("job-1", false).block();

        assertThat(detail).isNotNull();
        assertThat(detail.getPhase()).isEqualTo(JobPhase.ABORTED);
        assertThat(detail.getItems()).isEmpty();
        assertThat(detail.getRewriteItems()).isEmpty();
        verify(urlService, never()).listAllAttachments();
    }

    @Test
    void detailWithoutListsFallsBackWhenPersistedSummaryLacksSchemaVersion() {
        var job = job("job-1", JobPhase.CANCELLED, Instant.parse("2026-01-01T00:00:00Z"));
        var status = job.ensureStatus();
        status.setInFlightCount(0);
        status.setRollbackConflictCount(0);
        status.setExcludedRewriteCount(0);
        status.setOldAttachmentCleanupSummary(Map.of("DELETED", 1));
        status.setTargetCleanupSummary(Map.of("CLEANED", 1));
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        var retained = item("item-a", "old-1", UploadState.TRANSFERRED);
        retained.getStatus().setTargetCleanupState(TargetCleanupState.RETAINED_REFERENCED);
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(retained)));
        when(extensionOps.listRewriteItems("job-1")).thenReturn(Mono.just(List.of()));

        var detail = service.detail("job-1", false).block();

        assertThat(detail).isNotNull();
        assertThat(detail.isHasRetainedReferenced()).isTrue();
        assertThat(detail.getTargetCleanupSummary()).containsEntry("RETAINED_REFERENCED", 1);
        verify(extensionOps).listItems("job-1");
    }

    @Test
    void listItemsPaginatesFiltersByStateAndValidatesState() {
        var created = Instant.parse("2026-01-01T00:00:00Z");
        var job = job("job-1", JobPhase.PARTIALLY_FAILED, created);
        job.ensureSpec().setAttachmentNames(List.of("old-3", "old-2", "old-1"));
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(extensionOps.firstItemName("job-1"))
            .thenReturn(Mono.just(java.util.Optional.of("job-1-i000003")));
        when(extensionOps.pageItems("job-1", "FAILED", 0, 1))
            .thenReturn(Mono.just(new run.halo.app.extension.ListResult<>(1, 1, 2,
                List.of(item("job-1-i000003", "old-3", UploadState.FAILED)))));
        when(extensionOps.pageItems("job-1", null, 0, 20))
            .thenReturn(Mono.just(new run.halo.app.extension.ListResult<>(1, 20, 3,
                List.of(item("job-1-i000003", "old-3", UploadState.FAILED),
                    item("job-1-i000002", "old-2", UploadState.FAILED),
                    item("job-1-i000001", "old-1", UploadState.TRANSFERRED)))));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(
            item("job-1-i000001", "old-1", UploadState.TRANSFERRED),
            item("job-1-i000002", "old-2", UploadState.FAILED),
            item("job-1-i000003", "old-3", UploadState.FAILED))));

        var firstFailed = service.listItems("job-1", "FAILED", new PageParams(1, 1)).block();
        assertThat(firstFailed).isNotNull();
        assertThat(firstFailed.getTotal()).isEqualTo(2);
        assertThat(firstFailed.getPage()).isEqualTo(1);
        assertThat(firstFailed.getSize()).isEqualTo(1);
        assertThat(firstFailed.getItems()).extracting(i -> i.getName())
            .containsExactly("job-1-i000003");
        assertThat(firstFailed.hasNext()).isTrue();

        var allTransferred = service.listItems("job-1", null, new PageParams(1, 20)).block();
        assertThat(allTransferred.getTotal()).isEqualTo(3);
        assertThat(allTransferred.getItems()).extracting(i -> i.getName())
            .containsExactly("job-1-i000003", "job-1-i000002", "job-1-i000001");

        var unpaged = service.listItems("job-1", null, new PageParams(0, 0)).block();
        assertThat(unpaged.getItems()).hasSize(3);

        var unpagedFailed = service.listItems("job-1", "FAILED", new PageParams(0, 0)).block();
        assertThat(unpagedFailed.getItems()).extracting(i -> i.getName())
            .containsExactly("job-1-i000003", "job-1-i000002");

        assertThatThrownBy(() -> service.listItems("job-1", "bogus",
            new PageParams(1, 20)).block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.code()).isEqualTo("migration.request.invalid");
                assertThat(migrationError.details()).containsEntry("field", "state");
            });

        when(client.fetch(MigrationJob.class, "missing")).thenReturn(Mono.empty());
        assertThatThrownBy(() -> service.listItems("missing", null,
            new PageParams(1, 20)).block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> assertThat(((MigrationException) error).code())
                .isEqualTo("migration.job.notFound"));
    }

    @Test
    void pagedItemsFallBackToSelectionOrderForLegacyItemNames() {
        var job = job("job-1", JobPhase.PARTIALLY_FAILED,
            Instant.parse("2026-01-01T00:00:00Z"));
        job.ensureSpec().setAttachmentNames(List.of("old-3", "old-2", "old-1"));
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(extensionOps.firstItemName("job-1"))
            .thenReturn(Mono.just(java.util.Optional.of("item-ab12")));
        when(extensionOps.listItems("job-1")).thenReturn(Mono.just(List.of(
            item("item-1", "old-1", UploadState.FAILED),
            item("item-2", "old-2", UploadState.FAILED),
            item("item-3", "old-3", UploadState.FAILED))));

        var page1 = service.listItems("job-1", "FAILED", new PageParams(1, 2)).block();
        assertThat(page1).isNotNull();
        assertThat(page1.getTotal()).isEqualTo(3);
        assertThat(page1.getItems()).extracting(i -> i.getAttachmentName())
            .containsExactly("old-3", "old-2");
        assertThat(page1.hasNext()).isTrue();

        var page2 = service.listItems("job-1", "FAILED", new PageParams(2, 2)).block();
        assertThat(page2.getItems()).extracting(i -> i.getAttachmentName())
            .containsExactly("old-1");
        verify(extensionOps, never()).pageItems(any(), any(), org.mockito.ArgumentMatchers.anyInt(),
            org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void listRewriteItemsPaginatesAndFiltersByState() {
        var job = job("job-1", JobPhase.ROLLBACK_AWAITING_CONFLICT,
            Instant.parse("2026-01-01T00:00:00Z"));
        when(client.fetch(MigrationJob.class, "job-1")).thenReturn(Mono.just(job));
        when(extensionOps.pageRewriteItems("job-1", "ROLLBACK_CONFLICT", 0, 1))
            .thenReturn(Mono.just(new run.halo.app.extension.ListResult<>(1, 1, 2,
                List.of(rewriteItem("rewrite-1", RewriteItemState.ROLLBACK_CONFLICT,
                    "/spec/cover")))));
        when(extensionOps.pageRewriteItems("job-1", "ROLLBACK_CONFLICT", 1, 1))
            .thenReturn(Mono.just(new run.halo.app.extension.ListResult<>(2, 1, 2,
                List.of(rewriteItem("rewrite-3", RewriteItemState.ROLLBACK_CONFLICT,
                    "/spec/raw")))));

        var conflicts = service.listRewriteItems("job-1", "ROLLBACK_CONFLICT",
            new PageParams(1, 1)).block();
        assertThat(conflicts).isNotNull();
        assertThat(conflicts.getTotal()).isEqualTo(2);
        assertThat(conflicts.getItems()).extracting(r -> r.getName())
            .containsExactly("rewrite-1");
        assertThat(conflicts.hasNext()).isTrue();

        var page2 = service.listRewriteItems("job-1", "rollback_conflict",
            new PageParams(2, 1)).block();
        assertThat(page2.getItems()).extracting(r -> r.getName())
            .containsExactly("rewrite-3");

        assertThatThrownBy(() -> service.listRewriteItems("job-1", "bogus",
            new PageParams(1, 20)).block())
            .isInstanceOf(MigrationException.class)
            .satisfies(error -> {
                var migrationError = (MigrationException) error;
                assertThat(migrationError.code()).isEqualTo("migration.request.invalid");
                assertThat(migrationError.details()).containsEntry("field", "state");
            });
    }
}
