package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.config.TransferSettings;
import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.http.LinkCheck;
import cn.litx.storagemigrator.http.Reachability;
import cn.litx.storagemigrator.http.SafeAttachmentHttpClient;
import cn.litx.storagemigrator.http.SafeHttpException;
import cn.litx.storagemigrator.http.StreamResult;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.SourceCheck;
import cn.litx.storagemigrator.model.SourceCheckStatus;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.model.VerifyStatus;
import cn.litx.storagemigrator.scan.AttachmentLineageService;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.AttachmentPermalinks;
import cn.litx.storagemigrator.support.ExternalUrlSupport;
import cn.litx.storagemigrator.support.RepeatableFilePart;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.support.UploadFileNames;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.reactivestreams.Subscription;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import run.halo.app.core.attachment.ThumbnailSize;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Group;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Transfers one migration item: source snapshot check, streaming download,
 * upload through Halo's {@link AttachmentService}, waiting for the new link,
 * HEAD/Range verification, ledger append and failure cleanup. All state
 * transitions are persisted with optimistic-lock retries.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TransferItemProcessor {

    public static final String SOURCE_ATTACHMENT_MISSING = "SOURCE_ATTACHMENT_MISSING";
    public static final String SOURCE_CHANGED = "SOURCE_CHANGED";
    public static final String SOURCE_URL_UNRESOLVED = "SOURCE_URL_UNRESOLVED";
    public static final String UPLOAD_FAILED = "UPLOAD_FAILED";
    public static final String VERIFY_FAILED = "VERIFY_FAILED";
    public static final String LEDGER_WRITE_FAILED = "LEDGER_WRITE_FAILED";

    public static final Duration STREAM_IDLE_TIMEOUT = Duration.ofSeconds(15);
    public static final Duration STREAM_TOTAL_TIMEOUT = Duration.ofHours(24);
    public static final Duration LINK_WAIT = Duration.ofSeconds(30);
    public static final Duration LINK_POLL = Duration.ofMillis(500);
    public static final Duration COMPUTED_LINK_WAIT = Duration.ofSeconds(2);
    public static final long TOLERANCE_MIN_BYTES = 1024L * 1024L;
    public static final long MAX_UNKNOWN_SIZE_BYTES = 10L * 1024L * 1024L * 1024L;

    private final ReactiveExtensionClient client;
    private final AttachmentService attachmentService;
    private final AttachmentUrlService urlService;
    private final ExternalUrlSupport externalUrlSupport;
    private final SafeAttachmentHttpClient safeHttpClient;
    private final UrlLedgerService ledgerService;
    private final AttachmentCleanupService cleanupService;
    private final ExtensionOps extensionOps;
    private final TransferProgressService progressService;
    private final JobPauseCoordinator pauseCoordinator;

    /**
     * Processes one PENDING item to a terminal state. Never fails the
     * returned Mono for expected per-item errors; unexpected errors are
     * converted into FAILED as well.
     */
    public Mono<Void> process(MigrationJob job, String itemName, TransferSettings settings,
        JobRateLimiter rateLimiter) {
        return claimPendingItem(itemName)
            .flatMap(item -> {
                progressService.itemStarted(ctxJobName(job), itemName,
                    JobStatusCalculator.knownTotalBytes(item));
                var ctx = new TransferContext(job, itemName, item);
                return runPipeline(ctx, rateLimiter)
                    .onErrorResume(error -> handleUnexpected(ctx, error));
            });
    }

    /**
     * Atomically claims a PENDING item by persisting UPLOADING under optimistic
     * locking before any download or upload starts. Concurrent or repeated
     * processing attempts observe a non-PENDING state (or lose the update race)
     * and return empty, so one item is uploaded at most once.
     */
    private Mono<MigrationItem> claimPendingItem(String itemName) {
        return Mono.defer(() -> client.fetch(MigrationItem.class, itemName)
                .flatMap(item -> {
                    if (JobStatusCalculator.stateOf(item) != UploadState.PENDING) {
                        return Mono.empty();
                    }
                    var status = item.ensureStatus();
                    status.setUploadState(UploadState.UPLOADING);
                    status.setError(null);
                    ModelValidator.requireItem(item);
                    return client.update(item);
                }))
            .retryWhen(Retry.max(ExtensionOps.MAX_ATTEMPTS - 1)
                .filter(ErrorClassification::isOptimisticConflict));
    }

    private Mono<Void> runPipeline(TransferContext ctx, JobRateLimiter rateLimiter) {
        return sourceCheck(ctx, rateLimiter)
            .flatMap(proceed -> proceed ? verify(ctx) : Mono.just(false))
            .then();
    }

    // ------------------------------------------------------------------ source

    private Mono<Boolean> sourceCheck(TransferContext ctx, JobRateLimiter rateLimiter) {
        return fetchOptionalAttachment(ctx.attachmentName)
            .flatMap(optional -> {
                var current = optional.orElse(null);
                var check = AttachmentAccessor.checkSource(ctx.snapshot, ctx.sourcePolicyName,
                    current, Times.now());
                if (check.getStatus() == SourceCheckStatus.MISSING) {
                    return failWithoutCleanup(ctx, SOURCE_ATTACHMENT_MISSING,
                        "旧附件不存在或正在删除，请重新创建任务", check);
                }
                if (check.getStatus() == SourceCheckStatus.CHANGED) {
                    return failWithoutCleanup(ctx, SOURCE_CHANGED,
                        "旧附件关键字段已变化，请重新创建任务", check);
                }
                var currentSpec = current.getSpec();
                ctx.expectedSize = ctx.snapshot.getSize() != null && ctx.snapshot.getSize() > 0
                    ? ctx.snapshot.getSize()
                    : (currentSpec == null ? null : currentSpec.getSize());
                ctx.expectedMediaType = Texts.firstNonBlank(ctx.snapshot.getMediaType(),
                    currentSpec == null ? null : currentSpec.getMediaType());
                if (Texts.isBlank(ctx.expectedMediaType) && currentSpec != null) {
                    ctx.expectedMediaType = UploadFileNames.inferMediaType(
                        currentSpec.getDisplayName()).orElse(null);
                }
                ctx.lineage = AttachmentLineageService.lineageOf(current);
                if (Texts.isBlank(ctx.lineage)) {
                    ctx.lineage = ctx.attachmentName;
                }
                return urlService.resolvePermalink(current)
                    .map(Optional::of)
                    .defaultIfEmpty(Optional.empty())
                    .flatMap(permalinkOpt -> {
                        if (permalinkOpt.isEmpty()) {
                            return failWithoutCleanup(ctx, SOURCE_URL_UNRESOLVED,
                                "旧附件无法解析出公开链接，请配置站点外部访问地址", check);
                        }
                        ctx.sourceResolvedPermalink = permalinkOpt.get();
                        var absolute = externalUrlSupport.resolveAbsolute(ctx.sourceResolvedPermalink);
                        if (absolute.isEmpty()) {
                            return failWithoutCleanup(ctx, SOURCE_URL_UNRESOLVED,
                                "旧附件相对路径无法解析为站点绝对外部地址，请配置站点外部访问地址", check);
                        }
                        return openSource(ctx, check, current, absolute.get(), rateLimiter);
                    });
            });
    }

    private Mono<Boolean> openSource(TransferContext ctx, SourceCheck check, Attachment current,
        String absoluteUrl, JobRateLimiter rateLimiter) {
        long maxBytes = maxSourceBytes(ctx);
        return safeHttpClient.openStream(absoluteUrl, maxBytes, STREAM_IDLE_TIMEOUT,
                STREAM_TOTAL_TIMEOUT)
            .takeUntilOther(cancelSignal(ctx))
            .flatMap(stream -> handleStream(ctx, check, current, stream, maxBytes, rateLimiter))
            .onErrorResume(error -> failWithoutCleanup(ctx, UPLOAD_FAILED,
                sourceReadFailureMessage(error), check));
    }

    private Mono<Void> cancelSignal(TransferContext ctx) {
        return pauseCoordinator.cancelSignal(ctx.jobName, ctx.itemName);
    }

    /**
     * Adopts an existing new attachment (found through task annotations after
     * cancellation/rollback convergence or recovery) and runs the normal
     * link verification and ledger flow. Returns true when the item ends up
     * TRANSFERRED.
     */
    public Mono<Boolean> adoptAndVerify(MigrationJob job, String itemName, Attachment candidate) {
        if (job == null || candidate == null || candidate.getMetadata() == null
            || Texts.isBlank(candidate.getMetadata().getName())) {
            return Mono.just(false);
        }
        return Mono.defer(() -> client.fetch(MigrationItem.class, itemName)
            .switchIfEmpty(Mono.empty())
            .flatMap(item -> {
                var state = JobStatusCalculator.stateOf(item);
                if (state == UploadState.TRANSFERRED) {
                    return Mono.just(true);
                }
                if (JobStatusCalculator.isConcluded(state)) {
                    return Mono.just(false);
                }
                var ctx = new TransferContext(job, itemName, item);
                ctx.newAttachmentName = candidate.getMetadata().getName();
                ctx.newAttachment = candidate;
                ctx.totalBytes = JobStatusCalculator.knownTotalBytes(item);
                ctx.expectedSize = ctx.snapshot.getSize() != null && ctx.snapshot.getSize() > 0
                    ? ctx.snapshot.getSize() : null;
                return resolveAdoptContext(ctx).then(Mono.defer(() ->
                    extensionOps.update(MigrationItem.class, itemName, current -> {
                            var status = current.ensureStatus();
                            if (isTerminalUploadState(status.getUploadState())) {
                                return;
                            }
                            status.setUploadState(UploadState.UPLOADED);
                            status.setNewAttachmentName(ctx.newAttachmentName);
                            if (status.getTotalBytes() == null && ctx.totalBytes != null) {
                                status.setTotalBytes(ctx.totalBytes);
                            }
                            status.setError(null);
                        }, ModelValidator::requireItem)
                        .flatMap(updated -> {
                            var updatedState = JobStatusCalculator.stateOf(updated);
                            if (isTerminalUploadState(updatedState)) {
                                return Mono.just(updatedState == UploadState.TRANSFERRED);
                            }
                            progressService.itemStarted(ctx.jobName, ctx.itemName, ctx.totalBytes);
                            return verify(ctx);
                        })));
            }));
    }

    /**
     * Evaluates whether an existing target attachment can be adopted as the
     * item's new attachment (wait for link status and HEAD/Range check), used
     * by crash-orphan recovery before claiming. Does not modify the item.
     */
    public Mono<CandidateEvaluation> evaluateCandidate(MigrationJob job, String itemName,
        Attachment candidate) {
        if (job == null || candidate == null || candidate.getMetadata() == null
            || Texts.isBlank(candidate.getMetadata().getName())) {
            return Mono.just(CandidateEvaluation.invalid("candidate_invalid"));
        }
        return Mono.defer(() -> client.fetch(MigrationItem.class, itemName)
                .switchIfEmpty(Mono.empty())
                .flatMap(item -> {
                    var ctx = new TransferContext(job, itemName, item);
                    ctx.newAttachmentName = candidate.getMetadata().getName();
                    ctx.newAttachment = candidate;
                    ctx.expectedSize = ctx.snapshot.getSize() != null
                        && ctx.snapshot.getSize() > 0 ? ctx.snapshot.getSize() : null;
                    return resolveAdoptContext(ctx)
                        .then(resolveVerifiedLink(ctx))
                        .flatMap(linkOpt -> {
                            if (linkOpt.isEmpty()) {
                                return Mono.just(CandidateEvaluation.invalid(
                                    "new_link_missing"));
                            }
                            return checkNewLink(ctx, linkOpt.get())
                                .map(decision -> decision.outcome()
                                    == VerifyClassifier.Outcome.EXPLICIT_FAILURE
                                    ? CandidateEvaluation.invalid(decision.reason())
                                    : CandidateEvaluation.ok());
                        });
                }))
            .defaultIfEmpty(CandidateEvaluation.invalid("item_missing"))
            .onErrorResume(error -> Mono.just(CandidateEvaluation.invalid("evaluation_failed")));
    }

    private Mono<Void> resolveAdoptContext(TransferContext ctx) {
        return fetchOptionalAttachment(ctx.attachmentName).flatMap(oldOpt -> {
            var old = oldOpt.orElse(null);
            var oldSpec = old == null ? null : old.getSpec();
            var lineage = old == null ? null : AttachmentLineageService.lineageOf(old);
            ctx.lineage = Texts.isBlank(lineage) ? ctx.attachmentName : lineage;
            if (ctx.expectedSize == null && oldSpec != null && oldSpec.getSize() != null
                && oldSpec.getSize() > 0) {
                ctx.expectedSize = oldSpec.getSize();
            }
            ctx.expectedMediaType = Texts.firstNonBlank(ctx.snapshot.getMediaType(),
                oldSpec == null ? null : oldSpec.getMediaType());
            if (Texts.isBlank(ctx.expectedMediaType)) {
                ctx.expectedMediaType = UploadFileNames.inferMediaType(
                    ctx.snapshot.getDisplayName()).orElse(null);
            }
            return Mono.<Void>empty();
        });
    }

    private Mono<Boolean> handleStream(TransferContext ctx, SourceCheck check,
        Attachment current, StreamResult stream, long maxBytes, JobRateLimiter rateLimiter) {
        if (!stream.successful()) {
            cancelBody(stream.body());
            return failWithoutCleanup(ctx, UPLOAD_FAILED,
                "源文件读取失败（HTTP " + stream.statusCode() + "）", check);
        }
        if (stream.contentLength() != null && stream.contentLength() > maxBytes) {
            cancelBody(stream.body());
            return failWithoutCleanup(ctx, UPLOAD_FAILED, "源文件超过允许的最大字节数", check);
        }
        Long totalBytes = stream.contentLength() != null && stream.contentLength() > 0
            ? stream.contentLength()
            : (ctx.snapshot.getSize() != null && ctx.snapshot.getSize() > 0
                ? ctx.snapshot.getSize() : null);
        ctx.totalBytes = totalBytes;
        progressService.itemStarted(ctx.jobName, ctx.itemName, totalBytes);
        return extensionOps.update(MigrationItem.class, ctx.itemName, item -> {
                var status = item.ensureStatus();
                status.setSourceCheck(check);
                status.setUploadState(UploadState.UPLOADING);
                status.setTotalBytes(totalBytes);
                status.setBytesTransferred(0L);
                status.setError(null);
            }, ModelValidator::requireItem)
            .flatMap(item -> upload(ctx, stream, rateLimiter));
    }

    // ------------------------------------------------------------------ upload

    private Mono<Boolean> upload(TransferContext ctx, StreamResult stream,
        JobRateLimiter rateLimiter) {
        var mediaTypeString = Texts.firstNonBlank(ctx.expectedMediaType,
            UploadFileNames.inferMediaType(ctx.snapshot.getDisplayName()).orElse(null));
        var mediaType = parseMediaType(mediaTypeString);
        var filename = UploadFileNames.sanitize(ctx.snapshot.getDisplayName(), mediaTypeString,
            ctx.attachmentName);
        var username = Texts.defaultIfBlank(ctx.snapshot.getOwnerName(), ctx.job.getSpec().getCreatedBy());
        return Mono.fromCallable(
                () -> Files.createTempFile("storage-migrator-upload-", ".tmp"))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(tempFile -> spoolAndUpload(ctx, stream, rateLimiter, filename, mediaType,
                    username, tempFile)
                .doFinally(signal -> deleteTempFile(tempFile)));
    }

    /**
     * Spools the source stream to {@code tempFile} once (streaming, not in
     * memory), then uploads a {@link RepeatableFilePart} reading that file.
     * Halo handlers may subscribe to {@code FilePart.content()} several times
     * (for example local policy size/type validation followed by writing), and
     * the network source stream is single-subscription.
     */
    private Mono<Boolean> spoolAndUpload(TransferContext ctx, StreamResult stream,
        JobRateLimiter rateLimiter, String filename, MediaType mediaType, String username,
        Path tempFile) {
        var sourceSubscribed = new AtomicBoolean(false);
        var cancellation = cancelSignal(ctx);
        var countedBody = progressService.countBytes(ctx.jobName, ctx.itemName, stream.body());
        var body = rateLimiter.throttle(countedBody)
            .doOnSubscribe(subscription -> sourceSubscribed.set(true))
            .takeUntilOther(cancellation);
        return DataBufferUtils.write(body, tempFile)
            .subscribeOn(Schedulers.boundedElastic())
            .then(resolveGroup(ctx.snapshot.getGroupName(), ctx.jobName))
            .flatMap(groupOpt -> {
                String group = groupOpt.orElse(null);
                var filePart = new RepeatableFilePart(filename, tempFile, mediaType,
                    cancellation);
                return attachmentService.upload(username, ctx.targetPolicyName, group, filePart,
                        attachment -> applyBeforeCreating(ctx, attachment, filename))
                    .onErrorResume(error -> {
                        if (!sourceSubscribed.get()) {
                            cancelBody(stream.body());
                        }
                        log.warn("Upload failed for job {} item {}: {}", ctx.jobName,
                            ctx.itemName, ErrorClassification.safeReason(error));
                        return Mono.error(new UploadStageException(
                            uploadFailureMessage(error), error));
                    });
            })
            .flatMap(newAttachment -> {
                var newName = newAttachment.getMetadata() == null
                    ? null : newAttachment.getMetadata().getName();
                if (Texts.isBlank(newName)) {
                    return failWithoutCleanup(ctx, UPLOAD_FAILED,
                        "目标策略未返回新附件记录", null);
                }
                ctx.newAttachmentName = newName;
                ctx.newAttachment = newAttachment;
                return extensionOps.update(MigrationItem.class, ctx.itemName, item -> {
                        var status = item.ensureStatus();
                        status.setUploadState(UploadState.UPLOADED);
                        status.setNewAttachmentName(newName);
                        if (ctx.totalBytes != null) {
                            status.setTotalBytes(ctx.totalBytes);
                            status.setBytesTransferred(ctx.totalBytes);
                        }
                        status.setError(null);
                    }, ModelValidator::requireItem)
                    .doOnNext(updated -> progressService.itemState(ctx.jobName, ctx.itemName,
                        UploadState.UPLOADED))
                    .thenReturn(true);
            })
            .onErrorResume(UploadStageException.class, error -> failWithoutCleanup(ctx,
                UPLOAD_FAILED, error.getMessage(), null))
            .onErrorResume(error -> {
                // Upload already returned an attachment: any later failure must
                // clean it up instead of leaving an orphan in the target policy.
                if (Texts.isNotBlank(ctx.newAttachmentName)) {
                    log.warn("Failed to persist uploaded attachment for job {} item {}: {}",
                        ctx.jobName, ctx.itemName, ErrorClassification.safeReason(error));
                    return failAndCleanup(ctx, UPLOAD_FAILED,
                        "保存新附件记录失败（" + ErrorClassification.safeReason(error) + "）");
                }
                return failWithoutCleanup(ctx, UPLOAD_FAILED, uploadFailureMessage(error), null);
            });
    }

    private static void deleteTempFile(Path tempFile) {
        try {
            Files.deleteIfExists(tempFile);
        } catch (IOException ignored) {
            // Best-effort cleanup of the spool file.
        }
    }

    private Mono<Optional<String>> resolveGroup(String groupName, String jobName) {
        if (Texts.isBlank(groupName)) {
            return Mono.just(Optional.empty());
        }
        return client.fetch(Group.class, groupName)
            .map(group -> Optional.of(groupName))
            .defaultIfEmpty(Optional.empty())
            .doOnNext(found -> {
                if (found.isEmpty()) {
                    log.warn("Attachment group {} not found for job {}; falling back to empty group",
                        groupName, jobName);
                }
            })
            .onErrorResume(error -> {
                log.warn("Failed to check attachment group {} for job {}; falling back to empty group",
                    groupName, jobName);
                return Mono.just(Optional.empty());
            });
    }

    private void applyBeforeCreating(TransferContext ctx, Attachment attachment,
        String uploadFilename) {
        var spec = attachment.getSpec();
        if (spec == null) {
            spec = new Attachment.AttachmentSpec();
            attachment.setSpec(spec);
        }
        // Keep the display name only when the target policy handler actually
        // renamed the upload (e.g. random file name rules). A handler that
        // leaves the name alone sets displayName to our sanitized upload
        // filename, which must not replace the original source display name.
        var handlerDisplayName = spec.getDisplayName();
        if (Texts.isBlank(handlerDisplayName) || handlerDisplayName.equals(uploadFilename)) {
            spec.setDisplayName(ctx.snapshot.getDisplayName());
        }
        spec.setTags(ctx.snapshot.getTags() == null
            ? new LinkedHashSet<>()
            : new LinkedHashSet<>(ctx.snapshot.getTags()));
        var metadata = attachment.getMetadata();
        if (metadata == null) {
            metadata = new Metadata();
            attachment.setMetadata(metadata);
        }
        var annotations = metadata.getAnnotations() == null
            ? new LinkedHashMap<String, String>()
            : new LinkedHashMap<>(metadata.getAnnotations());
        annotations.put(MigrationConstants.ANNOTATION_MIGRATED_FROM, ctx.attachmentName);
        annotations.put(MigrationConstants.ANNOTATION_LINEAGE, ctx.lineage);
        annotations.put(MigrationConstants.ANNOTATION_MIGRATION_JOB, ctx.jobName);
        metadata.setAnnotations(annotations);
    }

    // ------------------------------------------------------------------ verify

    private Mono<Boolean> verify(TransferContext ctx) {
        progressService.itemState(ctx.jobName, ctx.itemName, UploadState.VERIFYING);
        return extensionOps.update(MigrationItem.class, ctx.itemName, item -> {
                var status = item.ensureStatus();
                if (isTerminalUploadState(status.getUploadState())) {
                    return;
                }
                status.setUploadState(UploadState.VERIFYING);
            }, ModelValidator::requireItem)
            .flatMap(ignored -> resolveVerifiedLink(ctx))
            .flatMap(linkResult -> {
                if (linkResult.isEmpty()) {
                    return failAndCleanup(ctx, VERIFY_FAILED, "新附件未生成有效链接");
                }
                var link = linkResult.get();
                return checkNewLink(ctx, link)
                    .flatMap(decision -> finishVerify(ctx, link, decision));
            });
    }

    private Mono<Optional<VerifiedLink>> resolveVerifiedLink(TransferContext ctx) {
        var name = ctx.newAttachmentName;
        return waitForPermalink(name, deadline(LINK_WAIT))
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    return Mono.just(Optional.<VerifiedLink>empty());
                }
                var record = optional.get();
                var status = record.getStatus();
                var permalink = AttachmentPermalinks.resolvePermalink(record);
                if (Texts.isNotBlank(permalink)) {
                    ctx.newAttachment = record;
                    return Mono.just(Optional.of(new VerifiedLink(permalink,
                        status == null ? Map.of() : copyMap(status.getThumbnails()))));
                }
                // Timed out without status: ask the handler to compute links, then
                // give the reconciler a short moment to persist them.
                return computeLinks(record)
                    .flatMap(computed -> waitForPermalink(name, deadline(COMPUTED_LINK_WAIT))
                        .map(statusized -> {
                            if (statusized.isPresent()) {
                                var latest = statusized.get();
                                var latestPermalink = AttachmentPermalinks
                                    .resolvePermalink(latest);
                                if (Texts.isNotBlank(latestPermalink)) {
                                    ctx.newAttachment = latest;
                                    var latestStatus = latest.getStatus();
                                    return Optional.of(new VerifiedLink(
                                        latestPermalink,
                                        latestStatus == null ? computed.thumbnails()
                                            : copyMap(latestStatus.getThumbnails())));
                                }
                            }
                            if (Texts.isBlank(computed.permalink())) {
                                return Optional.<VerifiedLink>empty();
                            }
                            ctx.newAttachment = record;
                            return Optional.of(computed);
                        }));
            });
    }

    private Mono<VerifiedLink> computeLinks(Attachment attachment) {
        var permalinkMono = attachmentService.getPermalink(attachment)
            .map(java.net.URI::toString)
            .map(AttachmentPermalinks::normalize)
            .filter(Texts::isNotBlank)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .onErrorResume(error -> Mono.just(Optional.empty()));
        var thumbnailsMono = attachmentService.getThumbnailLinks(attachment)
            .map(TransferItemProcessor::thumbnailMap)
            .defaultIfEmpty(Map.of())
            .onErrorResume(error -> Mono.just(Map.of()));
        return Mono.zip(permalinkMono, thumbnailsMono)
            .map(tuple -> new VerifiedLink(tuple.getT1().orElse(null), tuple.getT2()));
    }

    private static Map<String, String> thumbnailMap(Map<ThumbnailSize, java.net.URI> links) {
        var result = new LinkedHashMap<String, String>();
        if (links == null) {
            return result;
        }
        links.forEach((size, uri) -> {
            if (size != null && uri != null && Texts.isNotBlank(uri.toString())) {
                result.put(size.name(), uri.toString());
            }
        });
        return result;
    }

    private Mono<VerifyClassifier.Decision> checkNewLink(TransferContext ctx, VerifiedLink link) {
        var absolute = externalUrlSupport.resolveAbsolute(link.permalink());
        if (absolute.isEmpty()) {
            return Mono.just(new VerifyClassifier.Decision(
                VerifyClassifier.Outcome.UNVERIFIABLE, "new_url_unresolved"));
        }
        return safeHttpClient.checkLink(absolute.get())
            .defaultIfEmpty(new LinkCheck(Reachability.UNVERIFIABLE, 0, "no_result", null, null))
            .map(check -> VerifyClassifier.classify(check, ctx.expectedSize,
                ctx.expectedMediaType));
    }

    private Mono<Boolean> finishVerify(TransferContext ctx, VerifiedLink link,
        VerifyClassifier.Decision decision) {
        if (decision.outcome() == VerifyClassifier.Outcome.EXPLICIT_FAILURE) {
            log.warn("New link verification failed for job {} item {}: {}", ctx.jobName,
                ctx.itemName, decision.reason());
            return failAndCleanup(ctx, VERIFY_FAILED,
                VerifyClassifier.failureMessage(decision.reason()));
        }
        var generation = buildGeneration(ctx, link);
        return ledgerService.appendGeneration(ctx.lineage, generation)
            .onErrorResume(error -> {
                log.warn("Ledger append failed for job {} item {}: {}", ctx.jobName, ctx.itemName,
                    ErrorClassification.safeReason(error));
                return Mono.error(new LedgerStageException());
            })
            .flatMap(ledger -> persistTransferred(ctx, link, decision))
            .onErrorResume(LedgerStageException.class,
                error -> failAndCleanup(ctx, LEDGER_WRITE_FAILED, "写入 URL 历史台账失败"));
    }

    private AttachmentMigrationState.Generation buildGeneration(TransferContext ctx,
        VerifiedLink link) {
        var generation = new AttachmentMigrationState.Generation();
        generation.setJobName(ctx.jobName);
        generation.setSourceAttachmentName(ctx.attachmentName);
        generation.setSourcePermalink(Texts.firstNonBlank(ctx.snapshot.getPermalink(),
            ctx.sourceResolvedPermalink));
        generation.setSourceThumbnails(copyMap(ctx.snapshot.getThumbnails()));
        generation.setAttachmentName(ctx.newAttachmentName);
        generation.setPolicyName(ctx.targetPolicyName);
        generation.setSourcePolicyName(ctx.sourcePolicyName);
        generation.setAnnotations(UrlLedgerService.locationAnnotations(ctx.newAttachment));
        generation.setPermalink(link.permalink());
        generation.setThumbnails(link.thumbnails().isEmpty() ? null
            : new LinkedHashMap<>(link.thumbnails()));
        generation.setRevoked(null);
        generation.setRevokedAt(null);
        generation.setCreatedAt(Times.now());
        return generation;
    }

    private Mono<Boolean> persistTransferred(TransferContext ctx, VerifiedLink link,
        VerifyClassifier.Decision decision) {
        var verifyStatus = decision.outcome() == VerifyClassifier.Outcome.VERIFIED
            ? VerifyStatus.VERIFIED : VerifyStatus.UNVERIFIABLE;
        var verifyError = decision.outcome() == VerifyClassifier.Outcome.UNVERIFIABLE
            ? VerifyClassifier.unverifiableMessage(decision.reason()) : null;
        return extensionOps.update(MigrationItem.class, ctx.itemName, item -> {
                var status = item.ensureStatus();
                if (isTerminalUploadState(status.getUploadState())) {
                    return;
                }
                status.setUploadState(UploadState.TRANSFERRED);
                status.setNewAttachmentName(ctx.newAttachmentName);
                status.setNewPermalink(link.permalink());
                status.setNewThumbnails(link.thumbnails().isEmpty()
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(link.thumbnails()));
                status.setVerifyStatus(verifyStatus);
                status.setVerifyError(verifyError);
                if (status.getTotalBytes() == null && ctx.totalBytes != null) {
                    status.setTotalBytes(ctx.totalBytes);
                }
                long readBytes = trackerBytes(ctx);
                long finalBytes = readBytes > 0 ? readBytes
                    : (ctx.totalBytes != null ? ctx.totalBytes
                        : (status.getBytesTransferred() == null
                            ? 0L : status.getBytesTransferred()));
                status.setBytesTransferred(finalBytes);
                status.setError(null);
            }, ModelValidator::requireItem)
            .flatMap(updated -> {
                var status = updated.getStatus();
                if (status != null && status.getUploadState() == UploadState.TRANSFERRED) {
                    progressService.finishItem(ctx.jobName, ctx.itemName,
                        UploadState.TRANSFERRED, status.getBytesTransferred(),
                        status.getTotalBytes());
                }
                return Mono.just(true);
            });
    }

    private long trackerBytes(TransferContext ctx) {
        Long value = progressService.currentBytes(ctx.jobName, ctx.itemName);
        return value == null ? 0L : Math.max(0L, value);
    }

    // ------------------------------------------------------------------ outcomes

    private Mono<Boolean> failWithoutCleanup(TransferContext ctx, String code, String message,
        SourceCheck check) {
        return extensionOps.update(MigrationItem.class, ctx.itemName, item -> {
                var status = item.ensureStatus();
                if (check != null) {
                    status.setSourceCheck(check);
                }
                if (isTerminalUploadState(status.getUploadState())) {
                    return;
                }
                persistProgressBytes(ctx, status);
                status.setUploadState(UploadState.FAILED);
                status.setError(ErrorInfo.of(code, message));
            }, ModelValidator::requireItem)
            .flatMap(updated -> {
                var status = updated.getStatus();
                if (status != null && status.getUploadState() == UploadState.FAILED) {
                    progressService.finishItem(ctx.jobName, ctx.itemName, UploadState.FAILED,
                        status.getBytesTransferred(), status.getTotalBytes());
                }
                return Mono.just(false);
            });
    }

    private void persistProgressBytes(TransferContext ctx, MigrationItem.Status status) {
        long readBytes = trackerBytes(ctx);
        if (readBytes > 0 && (status.getBytesTransferred() == null
            || readBytes > status.getBytesTransferred())) {
            status.setBytesTransferred(readBytes);
        }
        if (status.getTotalBytes() == null && ctx.totalBytes != null) {
            status.setTotalBytes(ctx.totalBytes);
        }
    }

    private Mono<Boolean> failAndCleanup(TransferContext ctx, String code, String message) {
        boolean hasNewAttachment = Texts.isNotBlank(ctx.newAttachmentName);
        return extensionOps.update(MigrationItem.class, ctx.itemName, item -> {
                var status = item.ensureStatus();
                if (isTerminalUploadState(status.getUploadState())) {
                    return;
                }
                persistProgressBytes(ctx, status);
                status.setUploadState(UploadState.FAILED);
                status.setError(ErrorInfo.of(code, message));
                status.setVerifyStatus(null);
                status.setVerifyError(null);
                if (hasNewAttachment) {
                    status.setNewAttachmentName(ctx.newAttachmentName);
                    status.setTargetCleanupState(TargetCleanupState.PENDING);
                    status.setTargetCleanupError(null);
                }
            }, ModelValidator::requireItem)
            .flatMap(updated -> {
                var status = updated.getStatus();
                if (status != null && status.getUploadState() == UploadState.FAILED) {
                    progressService.finishItem(ctx.jobName, ctx.itemName, UploadState.FAILED,
                        status.getBytesTransferred(), status.getTotalBytes());
                }
                if (!hasNewAttachment || status == null
                    || status.getUploadState() != UploadState.FAILED
                    || status.getTargetCleanupState() != TargetCleanupState.PENDING) {
                    return Mono.just(false);
                }
                return cleanupService.cleanupNewAttachmentChecked(ctx.targetPolicyName,
                        ctx.newAttachmentName)
                    .flatMap(result -> extensionOps.update(MigrationItem.class, ctx.itemName,
                        item -> {
                            var itemStatus = item.ensureStatus();
                            itemStatus.setTargetCleanupState(result.state());
                            itemStatus.setTargetCleanupError(result.error());
                        }, ModelValidator::requireItem))
                    .thenReturn(false);
            });
    }

    private Mono<Void> handleUnexpected(TransferContext ctx, Throwable error) {
        log.warn("Unexpected transfer error for job {} item {}: {}", ctx.jobName, ctx.itemName,
            ErrorClassification.safeReason(error));
        return fetchOptionalItem(ctx.itemName).flatMap(optional -> {
            if (optional.isEmpty()) {
                return Mono.empty();
            }
            var state = JobStatusCalculator.stateOf(optional.get());
            if (isTerminalUploadState(state)) {
                return Mono.empty();
            }
            var message = "转存过程发生异常（" + ErrorClassification.safeReason(error) + "）";
            if (Texts.isNotBlank(ctx.newAttachmentName)) {
                return failAndCleanup(ctx, UPLOAD_FAILED, message).then();
            }
            return failWithoutCleanup(ctx, UPLOAD_FAILED, message, null).then();
        });
    }

    // ------------------------------------------------------------------ helpers

    private long maxSourceBytes(TransferContext ctx) {
        long policyLimit = 0L;
        var jobSpec = ctx.job.getSpec();
        if (jobSpec != null && jobSpec.getTargetPolicySnapshot() != null
            && jobSpec.getTargetPolicySnapshot().getParsedConstraints() != null
            && jobSpec.getTargetPolicySnapshot().getParsedConstraints().getMaxFileSize() != null) {
            policyLimit = Math.max(0L,
                jobSpec.getTargetPolicySnapshot().getParsedConstraints().getMaxFileSize());
        }
        long sourceSize = ctx.snapshot.getSize() == null
            ? 0L : Math.max(0L, ctx.snapshot.getSize());
        long base = Math.max(policyLimit, sourceSize);
        if (base <= 0) {
            return MAX_UNKNOWN_SIZE_BYTES;
        }
        long tolerance = Math.max(TOLERANCE_MIN_BYTES, base / 100);
        return base + tolerance;
    }

    private Mono<Optional<Attachment>> fetchOptionalAttachment(String name) {
        return client.fetch(Attachment.class, name)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty());
    }

    private Mono<Optional<MigrationItem>> fetchOptionalItem(String name) {
        return client.fetch(MigrationItem.class, name)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty());
    }

    private Mono<Optional<Attachment>> waitForPermalink(String name, long deadlineNanos) {
        return fetchOptionalAttachment(name).flatMap(optional -> {
            if (optional.isEmpty()) {
                return Mono.just(optional);
            }
            var status = optional.get().getStatus();
            if (status != null && Texts.isNotBlank(status.getPermalink())) {
                return Mono.just(optional);
            }
            if (System.nanoTime() >= deadlineNanos) {
                return Mono.just(optional);
            }
            return Mono.delay(LINK_POLL).then(waitForPermalink(name, deadlineNanos));
        });
    }

    private static void cancelBody(Flux<DataBuffer> body) {
        if (body == null) {
            return;
        }
        try {
            body.subscribe(new BaseSubscriber<DataBuffer>() {
                @Override
                protected void hookOnSubscribe(Subscription subscription) {
                    subscription.cancel();
                }
            });
        } catch (RuntimeException ignored) {
            // The connection will be disposed by the client side.
        }
    }

    private static boolean isTerminalUploadState(UploadState state) {
        return state == UploadState.TRANSFERRED
            || state == UploadState.FAILED
            || state == UploadState.ABANDONED;
    }

    private static MediaType parseMediaType(String mediaType) {
        if (Texts.isBlank(mediaType)) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        try {
            return MediaType.parseMediaType(mediaType);
        } catch (InvalidMediaTypeException error) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }

    private static String sourceReadFailureMessage(Throwable error) {
        if (findCause(error, JobPauseCoordinator.UploadAbortedException.class) != null) {
            return "任务取消，上传已中止";
        }
        var safe = findCause(error, SafeHttpException.class);
        if (safe != null) {
            return switch (safe.reason()) {
                case SafeHttpException.MAX_BYTES_EXCEEDED -> "源文件超过允许的最大字节数";
                case SafeHttpException.IDLE_TIMEOUT, SafeHttpException.TOTAL_TIMEOUT ->
                    "读取源文件超时";
                case SafeHttpException.BLOCKED_ADDRESS, SafeHttpException.INVALID_URL ->
                    "源文件地址被安全策略拒绝";
                default -> "源文件读取失败（" + safe.reason() + "）";
            };
        }
        return "源文件读取失败（" + ErrorClassification.safeReason(error) + "）";
    }

    private static String uploadFailureMessage(Throwable error) {
        if (findCause(error, JobPauseCoordinator.UploadAbortedException.class) != null) {
            return "任务取消，上传已中止";
        }
        var safe = findCause(error, SafeHttpException.class);
        if (safe != null) {
            return switch (safe.reason()) {
                case SafeHttpException.MAX_BYTES_EXCEEDED -> "源文件超过允许的最大字节数";
                case SafeHttpException.IDLE_TIMEOUT, SafeHttpException.TOTAL_TIMEOUT ->
                    "读取源文件超时";
                default -> "读取源文件失败（" + safe.reason() + "）";
            };
        }
        return "上传到目标策略失败（" + ErrorClassification.safeReason(error) + "）";
    }

    private static <T extends Throwable> T findCause(Throwable error, Class<T> type) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 16) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
            depth++;
        }
        return null;
    }

    private static Map<String, String> copyMap(Map<String, String> source) {
        var copy = new LinkedHashMap<String, String>();
        if (source != null) {
            source.forEach((key, value) -> {
                if (key != null && value != null) {
                    copy.put(key, value);
                }
            });
        }
        return copy;
    }

    private static long deadline(Duration duration) {
        return System.nanoTime() + duration.toNanos();
    }

    private static String ctxJobName(MigrationJob job) {
        return job == null || job.getMetadata() == null ? null : job.getMetadata().getName();
    }

    private record VerifiedLink(String permalink, Map<String, String> thumbnails) {
    }

    /** Result of evaluating an orphan candidate attachment for adoption. */
    public record CandidateEvaluation(boolean valid, String reason) {

        public static CandidateEvaluation ok() {
            return new CandidateEvaluation(true, null);
        }

        public static CandidateEvaluation invalid(String reason) {
            return new CandidateEvaluation(false, reason);
        }
    }

    private static final class UploadStageException extends RuntimeException {
        private UploadStageException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class LedgerStageException extends RuntimeException {
    }

    private static final class TransferContext {
        private final String jobName;
        private final String itemName;
        private final MigrationJob job;
        private final SourceSnapshot snapshot;
        private final String sourcePolicyName;
        private final String targetPolicyName;
        private final String attachmentName;
        private String lineage;
        private Long expectedSize;
        private String expectedMediaType;
        private Long totalBytes;
        private String sourceResolvedPermalink;
        private String newAttachmentName;
        private Attachment newAttachment;

        private TransferContext(MigrationJob job, String itemName, MigrationItem item) {
            this.jobName = job.getMetadata() == null ? null : job.getMetadata().getName();
            this.itemName = itemName;
            this.job = job;
            var itemSpec = item.getSpec();
            this.snapshot = itemSpec == null ? new SourceSnapshot()
                : itemSpec.getSourceSnapshot();
            this.sourcePolicyName = itemSpec == null ? null : itemSpec.getSourcePolicyName();
            this.targetPolicyName = itemSpec == null ? null : itemSpec.getTargetPolicyName();
            this.attachmentName = itemSpec == null ? null : itemSpec.getAttachmentName();
        }
    }
}
