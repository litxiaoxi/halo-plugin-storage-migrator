package cn.litx.storagemigrator.rewrite;

import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.ErrorClassification;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.match.UrlReplacer;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.scan.FieldRewrite;
import cn.litx.storagemigrator.scan.RecordContentRewriter;
import cn.litx.storagemigrator.scan.RewrittenRecord;
import cn.litx.storagemigrator.support.Digests;
import cn.litx.storagemigrator.support.ExcludedModels;
import cn.litx.storagemigrator.support.Texts;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;

/**
 * Processes a single rewrite item with write-ahead intents (implementation
 * §5.2/§5.3):
 * <ol>
 *   <li>{@code PENDING}: re-read the target record with its metadata.version,
 *       compute field replacements and digests, persist the {@code WRITING}
 *       intent, update the record once with optimistic locking and confirm
 *       {@code REWRITTEN}; conflict retries recompute from the latest content;</li>
 *   <li>{@code WRITING} convergence: compare stored before/after digests with
 *       the current field digests — all equal {@code afterHash} confirms
 *       {@code REWRITTEN}, all equal {@code beforeHash} retries the record
 *       update once, anything else marks {@code FAILED}.</li>
 * </ol>
 * Field contents are never persisted or logged; only paths, digests and counts.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RewriteItemProcessor {

    public static final int MAX_WRITE_ATTEMPTS = 3;

    static final String ERROR_UPDATE_CONFLICT = "UPDATE_CONFLICT";
    static final String ERROR_REWRITE_FAILED = "REWRITE_FAILED";
    static final String ERROR_STATE_INCONSISTENT = "REWRITE_STATE_INCONSISTENT";

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final RewriteCoordinator coordinator;

    /**
     * Processes one rewrite item according to its current state. {@code PENDING}
     * items are executed, {@code WRITING} items are converged; any other state
     * is left untouched.
     */
    public Mono<RewriteItem> process(String jobName, RewriteItem snapshot, UrlReplacer replacer) {
        var name = itemName(snapshot);
        if (Texts.isBlank(name)) {
            return Mono.empty();
        }
        return client.fetch(RewriteItem.class, name)
            .switchIfEmpty(Mono.empty())
            .flatMap(current -> {
                var state = stateOf(current);
                if (state == RewriteItemState.PENDING) {
                    return execute(jobName, name, current, replacer);
                }
                if (state == RewriteItemState.WRITING) {
                    return converge(jobName, name, current, replacer);
                }
                return Mono.just(current);
            });
    }

    // ------------------------------------------------------------------ PENDING

    private Mono<RewriteItem> execute(String jobName, String itemName, RewriteItem item,
        UrlReplacer replacer) {
        if (coordinator.isStopRequested(jobName)) {
            return Mono.empty();
        }
        var spec = item.getSpec();
        if (spec == null || Texts.isBlank(spec.getVersion()) || Texts.isBlank(spec.getKind())
            || Texts.isBlank(spec.getName())) {
            return markFailed(itemName, ERROR_REWRITE_FAILED, "改写项缺少目标记录定位");
        }
        var gvk = new GroupVersionKind(spec.getGroup() == null ? "" : spec.getGroup(),
            spec.getVersion(), spec.getKind());
        return fetchRecord(gvk, spec.getName())
            .flatMap(optional -> {
                if (optional.isEmpty() || isDeleting(optional.get())
                    || ExcludedModels.isExcluded(optional.get())) {
                    return markSkippedDeleted(itemName);
                }
                var record = optional.get();
                var rewritten = RecordContentRewriter.rewrite(dataOf(record), replacer);
                if (!rewritten.changed()) {
                    return markNoReference(itemName);
                }
                return writeWithRetries(jobName, itemName, gvk, spec.getName(), record,
                    rewritten, replacer, 0);
            });
    }

    private Mono<RewriteItem> writeWithRetries(String jobName, String itemName,
        GroupVersionKind gvk, String recordName, Unstructured record, RewrittenRecord rewritten,
        UrlReplacer replacer, int attempt) {
        if (coordinator.isStopRequested(jobName)) {
            return Mono.empty();
        }
        return persistIntent(itemName, rewritten)
            .flatMap(intentSaved -> {
                if (!intentSaved) {
                    return Mono.error(new RewriteAbortedException(
                        "rewrite item state changed concurrently"));
                }
                if (coordinator.isStopRequested(jobName)) {
                    // Stop requested before touching the record: the intent stays
                    // WRITING and recovery decides whether to retry or discard.
                    return Mono.empty();
                }
                var toUpdate = new Unstructured(copyData(rewritten.data()));
                return client.update(toUpdate)
                    .flatMap(updated -> markRewritten(itemName, versionOf(updated)))
                    .onErrorResume(error -> {
                        if (ErrorClassification.isNotFound(error)) {
                            return markSkippedDeleted(itemName);
                        }
                        if (ErrorClassification.isOptimisticConflict(error)) {
                            if (attempt + 1 >= MAX_WRITE_ATTEMPTS) {
                                return markFailed(itemName, ERROR_UPDATE_CONFLICT,
                                    "记录更新冲突重试耗尽");
                            }
                            return fetchRecord(gvk, recordName).flatMap(optional -> {
                                if (optional.isEmpty() || isDeleting(optional.get())) {
                                    return markSkippedDeleted(itemName);
                                }
                                var freshRecord = optional.get();
                                var recomputed = RecordContentRewriter.rewrite(
                                    dataOf(freshRecord), replacer);
                                if (!recomputed.changed()) {
                                    return markNoReference(itemName);
                                }
                                return writeWithRetries(jobName, itemName, gvk, recordName,
                                    freshRecord, recomputed, replacer, attempt + 1);
                            });
                        }
                        log.warn("Rewrite item {} failed to update record {}/{}/{}: {}",
                            itemName, gvk.group(), gvk.kind(), recordName,
                            ErrorClassification.safeReason(error));
                        return markFailedPreservingIntent(itemName, ERROR_REWRITE_FAILED,
                            "记录更新失败: " + ErrorClassification.safeReason(error));
                    });
            })
            .onErrorResume(RewriteAbortedException.class, error -> {
                log.warn("Rewrite item {} aborted: {}", itemName,
                    ErrorClassification.safeReason(error));
                return Mono.empty();
            });
    }

    private static final class RewriteAbortedException extends RuntimeException {

        private RewriteAbortedException(String message) {
            super(message);
        }
    }

    private Mono<Boolean> persistIntent(String itemName, RewrittenRecord rewritten) {
        var applied = new AtomicBoolean(false);
        var intents = toRewriteFields(rewritten.fields());
        return extensionOps.update(RewriteItem.class, itemName, current -> {
                applied.set(false);
                var state = stateOf(current);
                if (state != RewriteItemState.PENDING && state != RewriteItemState.WRITING) {
                    return;
                }
                var status = current.ensureStatus();
                status.setState(RewriteItemState.WRITING);
                status.setFields(intents);
                status.setReplacedCount(rewritten.totalReplacements());
                status.setConflict(null);
                status.setError(null);
                status.setRecordVersion(null);
                applied.set(true);
            }, ModelValidator::requireRewriteItem)
            .map(ignored -> applied.get());
    }

    // ------------------------------------------------------------------ WRITING convergence

    private Mono<RewriteItem> converge(String jobName, String itemName, RewriteItem item,
        UrlReplacer replacer) {
        var spec = item.getSpec();
        var fields = item.getStatus() == null ? null : item.getStatus().getFields();
        if (spec == null || Texts.isBlank(spec.getVersion()) || Texts.isBlank(spec.getKind())
            || Texts.isBlank(spec.getName())) {
            return markFailed(itemName, ERROR_STATE_INCONSISTENT, "改写项缺少目标记录定位");
        }
        if (fields == null || fields.isEmpty()) {
            return markFailed(itemName, ERROR_STATE_INCONSISTENT, "WRITING 状态缺少字段摘要");
        }
        var gvk = new GroupVersionKind(spec.getGroup() == null ? "" : spec.getGroup(),
            spec.getVersion(), spec.getKind());
        return fetchRecord(gvk, spec.getName())
            .flatMap(optional -> {
                if (optional.isEmpty() || isDeleting(optional.get())) {
                    return markSkippedDeleted(itemName);
                }
                var record = optional.get();
                boolean allAfter = true;
                boolean allBefore = true;
                boolean invalid = false;
                for (var field : fields) {
                    var lookup = RecordContentRewriter.lookup(dataOf(record), field.getPath());
                    if (!lookup.present() || !lookup.string()) {
                        invalid = true;
                        break;
                    }
                    var currentHash = Digests.sha256Hex(lookup.value());
                    if (!currentHash.equals(field.getAfterHash())) {
                        allAfter = false;
                    }
                    if (!currentHash.equals(field.getBeforeHash())) {
                        allBefore = false;
                    }
                }
                if (invalid || (!allAfter && !allBefore)) {
                    return markFailed(itemName, ERROR_STATE_INCONSISTENT,
                        "字段摘要与改写意图不一致");
                }
                if (allAfter) {
                    return markRewritten(itemName, versionOf(record));
                }
                // All fields still equal beforeHash: the record was not written.
                if (coordinator.isStopRequested(jobName)) {
                    return Mono.empty();
                }
                var recomputed = RecordContentRewriter.rewrite(dataOf(record), replacer);
                if (!matchesStoredIntent(fields, recomputed.fields())) {
                    return markFailed(itemName, ERROR_STATE_INCONSISTENT,
                        "重试改写结果与已持久化意图不一致");
                }
                var toUpdate = new Unstructured(copyData(recomputed.data()));
                return client.update(toUpdate)
                    .flatMap(updated -> markRewritten(itemName, versionOf(updated)))
                    .onErrorResume(error -> {
                        if (ErrorClassification.isNotFound(error)) {
                            return markSkippedDeleted(itemName);
                        }
                        if (ErrorClassification.isOptimisticConflict(error)) {
                            return markFailed(itemName, ERROR_UPDATE_CONFLICT,
                                "记录更新冲突重试耗尽");
                        }
                        log.warn("Rewrite item {} failed to retry writing record: {}", itemName,
                            ErrorClassification.safeReason(error));
                        return markFailedPreservingIntent(itemName, ERROR_REWRITE_FAILED,
                            "记录更新失败: " + ErrorClassification.safeReason(error));
                    });
            });
    }

    static boolean matchesStoredIntent(List<RewriteItem.RewriteField> stored,
        List<FieldRewrite> recomputed) {
        if (stored == null || recomputed == null || stored.size() != recomputed.size()) {
            return false;
        }
        var byPath = new LinkedHashMap<String, FieldRewrite>();
        for (var field : recomputed) {
            byPath.put(field.path(), field);
        }
        for (var field : stored) {
            var match = byPath.get(field.getPath());
            if (match == null
                || !equalsHex(match.beforeHash(), field.getBeforeHash())
                || !equalsHex(match.afterHash(), field.getAfterHash())
                || match.replacements() != (field.getReplacements() == null
                    ? 0 : field.getReplacements())) {
                return false;
            }
        }
        return true;
    }

    private static boolean equalsHex(String left, String right) {
        return left != null && left.equals(right);
    }

    // ------------------------------------------------------------------ state transitions

    private Mono<RewriteItem> markRewritten(String itemName, Long recordVersion) {
        var applied = new AtomicBoolean(false);
        return extensionOps.update(RewriteItem.class, itemName, current -> {
                applied.set(false);
                if (stateOf(current) != RewriteItemState.WRITING) {
                    return;
                }
                var status = current.ensureStatus();
                status.setState(RewriteItemState.REWRITTEN);
                status.setRecordVersion(recordVersion);
                status.setError(null);
                status.setConflict(null);
                applied.set(true);
            }, ModelValidator::requireRewriteItem)
            .flatMap(updated -> applied.get()
                ? Mono.just(updated)
                : client.fetch(RewriteItem.class, itemName).defaultIfEmpty(updated))
            .onErrorResume(error -> {
                // The record update succeeded; leave WRITING for recovery convergence.
                log.warn("Failed to confirm REWRITTEN for rewrite item {}: {}", itemName,
                    ErrorClassification.safeReason(error));
                return client.fetch(RewriteItem.class, itemName)
                    .map(Optional::of)
                    .defaultIfEmpty(Optional.empty())
                    .flatMap(optional -> optional.<Mono<RewriteItem>>map(Mono::just)
                        .orElseGet(Mono::empty));
            });
    }

    private Mono<RewriteItem> markNoReference(String itemName) {
        return transition(itemName, null, current -> {
            var status = current.ensureStatus();
            status.setState(RewriteItemState.NO_REFERENCE);
            status.setFields(null);
            status.setReplacedCount(0);
            status.setConflict(null);
            status.setError(null);
            status.setRecordVersion(null);
        });
    }

    private Mono<RewriteItem> markSkippedDeleted(String itemName) {
        return transition(itemName, null, current -> {
            var status = current.ensureStatus();
            status.setState(RewriteItemState.SKIPPED_DELETED);
            status.setError(null);
            status.setConflict(null);
        });
    }

    /**
     * Marks a PENDING/WRITING item FAILED after an unexpected processing error
     * so the operator can retry or exclude it instead of leaving it stuck.
     * A WRITING item with persisted field digests keeps that intent: the
     * record update may already have been applied, so convergence (or
     * rollback) must decide the outcome from the digests.
     */
    public Mono<RewriteItem> failAfterError(String itemName, Throwable error) {
        var message = "改写过程异常: " + ErrorClassification.safeReason(error);
        return client.fetch(RewriteItem.class, itemName)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    return Mono.empty();
                }
                if (hasWritingIntent(optional.get())) {
                    return Mono.just(optional.get());
                }
                return markFailedPreservingIntent(itemName, ERROR_REWRITE_FAILED, message);
            })
            .onErrorResume(failure -> {
                log.warn("Failed to mark rewrite item {} FAILED: {}", itemName,
                    ErrorClassification.safeReason(failure));
                return Mono.empty();
            });
    }

    private Mono<RewriteItem> markFailed(String itemName, String code, String message) {
        return markFailed(itemName, code, message, false);
    }

    /**
     * Marks FAILED but leaves a WRITING item with persisted field digests
     * untouched so convergence (or rollback) can resolve the write outcome.
     */
    private Mono<RewriteItem> markFailedPreservingIntent(String itemName, String code,
        String message) {
        return markFailed(itemName, code, message, true);
    }

    private Mono<RewriteItem> markFailed(String itemName, String code, String message,
        boolean preserveWritingIntent) {
        var applied = new AtomicBoolean(false);
        return extensionOps.update(RewriteItem.class, itemName, current -> {
                applied.set(false);
                if (preserveWritingIntent && hasWritingIntent(current)) {
                    return;
                }
                var state = stateOf(current);
                if (state != RewriteItemState.PENDING && state != RewriteItemState.WRITING
                    && state != RewriteItemState.FAILED) {
                    return;
                }
                var status = current.ensureStatus();
                status.setState(RewriteItemState.FAILED);
                status.setError(ErrorInfo.of(code, message));
                applied.set(true);
            }, ModelValidator::requireRewriteItem)
            .map(updated -> updated)
            .onErrorResume(error -> {
                log.warn("Failed to mark rewrite item {} FAILED: {}", itemName,
                    ErrorClassification.safeReason(error));
                return client.fetch(RewriteItem.class, itemName)
                    .map(Optional::of)
                    .defaultIfEmpty(Optional.empty())
                    .flatMap(optional -> optional.<Mono<RewriteItem>>map(Mono::just)
                        .orElseGet(Mono::empty));
            });
    }

    private static boolean hasWritingIntent(RewriteItem item) {
        if (stateOf(item) != RewriteItemState.WRITING) {
            return false;
        }
        var fields = item.getStatus() == null ? null : item.getStatus().getFields();
        return fields != null && !fields.isEmpty();
    }

    private Mono<RewriteItem> transition(String itemName, RewriteItemState requiredState,
        java.util.function.Consumer<RewriteItem> mutation) {
        var applied = new AtomicBoolean(false);
        return extensionOps.update(RewriteItem.class, itemName, current -> {
                applied.set(false);
                var state = stateOf(current);
                if (requiredState != null && state != requiredState) {
                    return;
                }
                if (requiredState == null && state != RewriteItemState.PENDING
                    && state != RewriteItemState.WRITING) {
                    return;
                }
                mutation.accept(current);
                applied.set(true);
            }, ModelValidator::requireRewriteItem)
            .map(updated -> updated)
            .onErrorResume(error -> {
                log.warn("Failed to transition rewrite item {}: {}", itemName,
                    ErrorClassification.safeReason(error));
                return client.fetch(RewriteItem.class, itemName)
                    .map(Optional::of)
                    .defaultIfEmpty(Optional.empty())
                    .flatMap(optional -> optional.<Mono<RewriteItem>>map(Mono::just)
                        .orElseGet(Mono::empty));
            });
    }

    // ------------------------------------------------------------------ helpers

    private Mono<Optional<Unstructured>> fetchRecord(GroupVersionKind gvk, String name) {
        return client.fetch(gvk, name)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .onErrorResume(error -> {
                if (ErrorClassification.isNotFound(error)) {
                    return Mono.just(Optional.empty());
                }
                return Mono.error(error);
            });
    }

    private static boolean isDeleting(Unstructured record) {
        return record.getMetadata() != null
            && record.getMetadata().getDeletionTimestamp() != null;
    }

    private static Long versionOf(Unstructured record) {
        return record.getMetadata() == null ? null : record.getMetadata().getVersion();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(Unstructured record) {
        return (Map<String, Object>) record.getData();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyData(Map<String, Object> data) {
        return (Map<String, Object>) copyValue(data);
    }

    private static Object copyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            var copy = new LinkedHashMap<Object, Object>();
            for (var entry : map.entrySet()) {
                copy.put(entry.getKey(), copyValue(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            var copy = new ArrayList<Object>(list.size());
            for (var element : list) {
                copy.add(copyValue(element));
            }
            return copy;
        }
        return value;
    }

    private static List<RewriteItem.RewriteField> toRewriteFields(List<FieldRewrite> fields) {
        var result = new ArrayList<RewriteItem.RewriteField>();
        for (var field : fields) {
            var rewriteField = new RewriteItem.RewriteField();
            rewriteField.setPath(field.path());
            rewriteField.setReplacements(field.replacements());
            rewriteField.setAttachmentNames(new ArrayList<>(new LinkedHashSet<>(
                field.attachmentNames())));
            rewriteField.setBeforeHash(field.beforeHash());
            rewriteField.setAfterHash(field.afterHash());
            result.add(rewriteField);
        }
        return result;
    }

    static RewriteItemState stateOf(RewriteItem item) {
        if (item == null || item.getStatus() == null || item.getStatus().getState() == null) {
            return RewriteItemState.PENDING;
        }
        return item.getStatus().getState();
    }

    static String itemName(RewriteItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }
}
