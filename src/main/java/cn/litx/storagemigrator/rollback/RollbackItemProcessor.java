package cn.litx.storagemigrator.rollback;

import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.extension.RewriteItem;
import cn.litx.storagemigrator.job.ErrorClassification;
import cn.litx.storagemigrator.job.ExtensionOps;
import cn.litx.storagemigrator.match.UrlPatternBuilder;
import cn.litx.storagemigrator.match.UrlReplacement;
import cn.litx.storagemigrator.match.UrlReplacer;
import cn.litx.storagemigrator.model.ConflictAction;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.model.RewriteConflictReason;
import cn.litx.storagemigrator.model.RewriteItemState;
import cn.litx.storagemigrator.model.RewriteMappingEntry;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.scan.RecordContentRewriter;
import cn.litx.storagemigrator.support.Digests;
import cn.litx.storagemigrator.support.Texts;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;

/**
 * Shared rollback logic for whole-job and single-record rollback
 * (implementation §6.1/§6.2):
 * <ul>
 *   <li>builds the inverse mapping ({@code newUrl → oldUrl}) from
 *       {@code MigrationJob.status.rewriteMapping};</li>
 *   <li>compares each affected field's current SHA-256 digest with the stored
 *       {@code beforeHash}/{@code afterHash}: all {@code afterHash} → inverse
 *       replace and update once with optimistic locking; all {@code beforeHash}
 *       → idempotent {@code ROLLED_BACK}; otherwise {@code ROLLBACK_CONFLICT}
 *       with per-field reasons;</li>
 *   <li>applies {@code OVERWRITE}/{@code SKIP} conflict actions.</li>
 * </ul>
 * Field contents are never persisted or logged; only paths and digests.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RollbackItemProcessor {

    public static final int MAX_UPDATE_ATTEMPTS = 3;

    private final ReactiveExtensionClient client;
    private final ExtensionOps extensionOps;
    private final AttachmentUrlService urlService;

    // ------------------------------------------------------------------ inverse mapping

    /** Builds the inverse {@code newUrl → oldUrl} replacer from a job's frozen mapping. */
    public UrlReplacer inverseReplacer(MigrationJob job) {
        var entries = job == null || job.getStatus() == null
            ? null : job.getStatus().getRewriteMapping();
        return inverseReplacer(entries);
    }

    public UrlReplacer inverseReplacer(List<RewriteMappingEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return UrlReplacer.empty();
        }
        var builder = new UrlPatternBuilder(urlService.siteOrigin());
        var replacements = new ArrayList<UrlReplacement>();
        var seenNewUrls = new LinkedHashSet<String>();
        var inverseRenames = new LinkedHashMap<String, String>();
        for (var entry : entries) {
            if (entry == null) {
                continue;
            }
            var oldAttachmentName = Texts.trimToNull(entry.getAttachmentName());
            var newAttachmentName = Texts.trimToNull(entry.getNewAttachmentName());
            if (oldAttachmentName != null && newAttachmentName != null
                && !oldAttachmentName.equals(newAttachmentName)) {
                inverseRenames.putIfAbsent(newAttachmentName, oldAttachmentName);
            }
            var newUrl = Texts.trimToNull(entry.getNewUrl());
            var oldUrl = Texts.trimToNull(entry.getOldUrl());
            if (newUrl == null || oldUrl == null || newUrl.equals(oldUrl)) {
                continue;
            }
            var canonical = builder.canonicalize(newUrl);
            var key = canonical == null || canonical.isBlank() ? newUrl : canonical;
            if (!seenNewUrls.add(key)) {
                // One new URL can only revert to one old URL; first mapping wins.
                continue;
            }
            replacements.add(new UrlReplacement(newUrl, oldUrl, entry.getAttachmentName()));
        }
        return UrlReplacer.of(builder, replacements, inverseRenames);
    }

    // ------------------------------------------------------------------ rewritten items

    /**
     * Rolls back one {@code REWRITTEN} item: restores non-conflicting fields,
     * skips deleted records, marks already-restored fields idempotently or
     * persists conflicts without overwriting.
     */
    public Mono<RewriteItem> rollbackRewritten(MigrationJob job, RewriteItem snapshot) {
        return rollbackRewrittenUsing(inverseReplacer(job), snapshot);
    }

    /**
     * Rolls back one {@code REWRITTEN} item with a prebuilt inverse replacer,
     * so a rollback pass builds the mapping once instead of once per item.
     */
    public Mono<RewriteItem> rollbackRewrittenUsing(UrlReplacer inverse, RewriteItem snapshot) {
        return runDetection(itemName(snapshot), inverse,
            Set.of(RewriteItemState.REWRITTEN), RewriteItemState.ROLLED_BACK, 0);
    }

    /**
     * Rolls back one {@code WRITING} item after converging its intent:
     * all {@code afterHash} → treated as written and restored; all
     * {@code beforeHash} → {@code ROLLBACK_SKIPPED_UNWRITTEN}; anything else
     * becomes {@code ROLLBACK_CONFLICT}.
     */
    public Mono<RewriteItem> rollbackWriting(MigrationJob job, RewriteItem snapshot) {
        return rollbackWritingUsing(inverseReplacer(job), snapshot);
    }

    /**
     * Rolls back one {@code WRITING} item with a prebuilt inverse replacer,
     * so a rollback pass builds the mapping once instead of once per item.
     */
    public Mono<RewriteItem> rollbackWritingUsing(UrlReplacer inverse, RewriteItem snapshot) {
        return runDetection(itemName(snapshot), inverse,
            Set.of(RewriteItemState.WRITING), RewriteItemState.ROLLBACK_SKIPPED_UNWRITTEN, 0);
    }

    private Mono<RewriteItem> runDetection(String itemName, UrlReplacer inverse,
        Set<RewriteItemState> allowedStates, RewriteItemState beforeState, int attempt) {
        if (Texts.isBlank(itemName)) {
            return Mono.empty();
        }
        return client.fetch(RewriteItem.class, itemName)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    return Mono.empty();
                }
                var current = optional.get();
                if (!allowedStates.contains(stateOf(current))) {
                    return Mono.just(current);
                }
                return evaluateAndRestore(current, inverse, allowedStates, beforeState, attempt);
            });
    }

    private Mono<RewriteItem> evaluateAndRestore(RewriteItem item, UrlReplacer inverse,
        Set<RewriteItemState> allowedStates, RewriteItemState beforeState, int attempt) {
        var spec = item.getSpec();
        if (spec == null || Texts.isBlank(spec.getVersion()) || Texts.isBlank(spec.getKind())
            || Texts.isBlank(spec.getName())) {
            return Mono.error(new IllegalStateException("RewriteItem target record is missing"));
        }
        var gvk = new GroupVersionKind(spec.getGroup() == null ? "" : spec.getGroup(),
            spec.getVersion(), spec.getKind());
        var fields = item.getStatus() == null ? null : item.getStatus().getFields();
        var effectiveFields = fields == null ? List.<RewriteItem.RewriteField>of() : fields;
        return fetchRecord(gvk, spec.getName()).flatMap(optional -> {
            if (optional.isEmpty() || isDeleting(optional.get())) {
                return transition(item, allowedStates, status -> {
                    status.setState(RewriteItemState.ROLLBACK_SKIPPED_DELETED);
                    status.setConflict(null);
                    status.setError(null);
                });
            }
            var record = optional.get();
            var evaluation = evaluate(dataOf(record), effectiveFields);
            if (evaluation.allBefore()) {
                return transition(item, allowedStates, status -> {
                    status.setState(beforeState);
                    status.setConflict(null);
                    status.setError(null);
                });
            }
            if (!evaluation.allAfter()) {
                return markConflict(item, allowedStates, evaluation.conflicts());
            }
            var paths = effectiveFields.stream()
                .map(RewriteItem.RewriteField::getPath)
                .toList();
            var rewritten = RecordContentRewriter.rewritePaths(dataOf(record), paths, inverse);
            if (!rewritten.changed()) {
                log.warn("Rollback of rewrite item {} found no new URL to replace",
                    itemName(item));
                return transition(item, allowedStates, status -> {
                    status.setState(RewriteItemState.ROLLED_BACK);
                    status.setConflict(null);
                    status.setError(null);
                    status.setRecordVersion(versionOf(record));
                });
            }
            var toUpdate = new Unstructured(copyData(rewritten.data()));
            return client.update(toUpdate)
                .flatMap(updated -> transition(item, allowedStates, status -> {
                    status.setState(RewriteItemState.ROLLED_BACK);
                    status.setConflict(null);
                    status.setError(null);
                    status.setRecordVersion(versionOf(updated));
                }))
                .onErrorResume(error -> {
                    if (ErrorClassification.isNotFound(error)) {
                        return transition(item, allowedStates, status -> {
                            status.setState(RewriteItemState.ROLLBACK_SKIPPED_DELETED);
                            status.setConflict(null);
                            status.setError(null);
                        });
                    }
                    if (ErrorClassification.isOptimisticConflict(error)
                        && attempt + 1 < MAX_UPDATE_ATTEMPTS) {
                        return Mono.defer(() -> runDetection(itemName(item), inverse,
                            allowedStates, beforeState, attempt + 1));
                    }
                    return Mono.error(error);
                });
        });
    }

    /** Marks {@code PENDING}/{@code FAILED} (and converged unwritten) items skipped. */
    public Mono<RewriteItem> markSkippedUnwritten(RewriteItem snapshot) {
        return transition(snapshot,
            Set.of(RewriteItemState.PENDING, RewriteItemState.FAILED, RewriteItemState.WRITING),
            status -> {
                status.setState(RewriteItemState.ROLLBACK_SKIPPED_UNWRITTEN);
                status.setConflict(null);
                status.setError(null);
            });
    }

    // ------------------------------------------------------------------ conflict resolution

    /** Applies {@code OVERWRITE} or {@code SKIP} to a {@code ROLLBACK_CONFLICT} item. */
    public Mono<RewriteItem> applyConflictAction(MigrationJob job, RewriteItem snapshot,
        ConflictAction action) {
        var name = itemName(snapshot);
        if (Texts.isBlank(name)) {
            return Mono.empty();
        }
        return client.fetch(RewriteItem.class, name)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    return Mono.empty();
                }
                var current = optional.get();
                if (stateOf(current) != RewriteItemState.ROLLBACK_CONFLICT) {
                    return Mono.just(current);
                }
                if (action == ConflictAction.SKIP) {
                    return transition(current, Set.of(RewriteItemState.ROLLBACK_CONFLICT),
                        status -> {
                            status.setState(RewriteItemState.ROLLBACK_SKIPPED_USER);
                            status.setConflict(null);
                            status.setError(null);
                        });
                }
                return overwrite(current, inverseReplacer(job), 0);
            });
    }

    private Mono<RewriteItem> overwrite(RewriteItem item, UrlReplacer inverse, int attempt) {
        var spec = item.getSpec();
        if (spec == null || Texts.isBlank(spec.getVersion()) || Texts.isBlank(spec.getKind())
            || Texts.isBlank(spec.getName())) {
            return Mono.error(new IllegalStateException("RewriteItem target record is missing"));
        }
        var gvk = new GroupVersionKind(spec.getGroup() == null ? "" : spec.getGroup(),
            spec.getVersion(), spec.getKind());
        var fields = item.getStatus() == null || item.getStatus().getFields() == null
            ? List.<RewriteItem.RewriteField>of() : item.getStatus().getFields();
        return fetchRecord(gvk, spec.getName()).flatMap(optional -> {
            if (optional.isEmpty() || isDeleting(optional.get())) {
                return transition(item, Set.of(RewriteItemState.ROLLBACK_CONFLICT), status -> {
                    status.setState(RewriteItemState.ROLLBACK_SKIPPED_DELETED);
                    status.setConflict(null);
                    status.setError(null);
                });
            }
            var record = optional.get();
            var data = dataOf(record);
            var paths = new ArrayList<String>();
            for (var field : fields) {
                var lookup = RecordContentRewriter.lookup(data, field.getPath());
                if (!lookup.present() || !lookup.string()) {
                    continue;
                }
                var currentHash = Digests.sha256Hex(lookup.value());
                if (currentHash.equals(field.getBeforeHash())) {
                    // Already restored: keep as is.
                    continue;
                }
                paths.add(field.getPath());
            }
            if (paths.isEmpty()) {
                return transition(item, Set.of(RewriteItemState.ROLLBACK_CONFLICT), status -> {
                    status.setState(RewriteItemState.ROLLED_BACK);
                    status.setConflict(null);
                    status.setError(null);
                    status.setRecordVersion(versionOf(record));
                });
            }
            var rewritten = RecordContentRewriter.rewritePaths(data, paths, inverse);
            if (!rewritten.changed()) {
                return transition(item, Set.of(RewriteItemState.ROLLBACK_CONFLICT), status -> {
                    status.setState(RewriteItemState.ROLLED_BACK);
                    status.setConflict(null);
                    status.setError(null);
                    status.setRecordVersion(versionOf(record));
                });
            }
            var toUpdate = new Unstructured(copyData(rewritten.data()));
            return client.update(toUpdate)
                .flatMap(updated -> transition(item, Set.of(RewriteItemState.ROLLBACK_CONFLICT),
                    status -> {
                        status.setState(RewriteItemState.ROLLED_BACK);
                        status.setConflict(null);
                        status.setError(null);
                        status.setRecordVersion(versionOf(updated));
                    }))
                .onErrorResume(error -> {
                    if (ErrorClassification.isNotFound(error)) {
                        return transition(item, Set.of(RewriteItemState.ROLLBACK_CONFLICT),
                            status -> {
                                status.setState(RewriteItemState.ROLLBACK_SKIPPED_DELETED);
                                status.setConflict(null);
                                status.setError(null);
                            });
                    }
                    if (ErrorClassification.isOptimisticConflict(error)
                        && attempt + 1 < MAX_UPDATE_ATTEMPTS) {
                        return Mono.defer(() -> reloadAndOverwrite(itemName(item), inverse,
                            attempt + 1));
                    }
                    return Mono.error(error);
                });
        });
    }

    private Mono<RewriteItem> reloadAndOverwrite(String itemName, UrlReplacer inverse,
        int attempt) {
        return client.fetch(RewriteItem.class, itemName)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty())
            .flatMap(optional -> {
                if (optional.isEmpty()) {
                    return Mono.empty();
                }
                var current = optional.get();
                if (stateOf(current) != RewriteItemState.ROLLBACK_CONFLICT) {
                    return Mono.just(current);
                }
                return overwrite(current, inverse, attempt);
            });
    }

    // ------------------------------------------------------------------ evaluation

    private Mono<RewriteItem> markConflict(RewriteItem item, Set<RewriteItemState> allowedStates,
        List<ConflictField> conflicts) {
        var conflictFields = new ArrayList<RewriteItem.RewriteConflictField>();
        for (var conflict : conflicts) {
            var field = new RewriteItem.RewriteConflictField();
            field.setPath(conflict.path());
            field.setReason(conflict.reason());
            field.setCurrentHash(conflict.currentHash());
            field.setExpectedHash(conflict.expectedHash());
            conflictFields.add(field);
        }
        return transition(item, allowedStates, status -> {
            status.setState(RewriteItemState.ROLLBACK_CONFLICT);
            var conflict = new RewriteItem.RewriteConflict();
            conflict.setFields(conflictFields);
            status.setConflict(conflict);
            status.setError(null);
        });
    }

    static Evaluation evaluate(Map<String, Object> data,
        List<RewriteItem.RewriteField> fields) {
        if (fields == null || fields.isEmpty()) {
            return new Evaluation(true, false, true, List.of());
        }
        boolean allStrings = true;
        boolean allAfter = true;
        boolean allBefore = true;
        var conflicts = new ArrayList<ConflictField>();
        for (var field : fields) {
            var lookup = RecordContentRewriter.lookup(data, field.getPath());
            var expected = field.getAfterHash() != null
                ? field.getAfterHash() : field.getBeforeHash();
            if (!lookup.present()) {
                allStrings = false;
                allAfter = false;
                allBefore = false;
                conflicts.add(new ConflictField(field.getPath(), RewriteConflictReason.MISSING,
                    null, expected));
                continue;
            }
            if (!lookup.string()) {
                allStrings = false;
                allAfter = false;
                allBefore = false;
                conflicts.add(new ConflictField(field.getPath(), RewriteConflictReason.NOT_STRING,
                    null, expected));
                continue;
            }
            var hash = Digests.sha256Hex(lookup.value());
            if (!hash.equals(field.getAfterHash())) {
                allAfter = false;
                conflicts.add(new ConflictField(field.getPath(), RewriteConflictReason.MODIFIED,
                    hash, expected));
            }
            if (!hash.equals(field.getBeforeHash())) {
                allBefore = false;
            }
        }
        return new Evaluation(allStrings, allAfter, allBefore, conflicts);
    }

    private Mono<RewriteItem> transition(RewriteItem snapshot, Set<RewriteItemState> allowedStates,
        java.util.function.Consumer<RewriteItem.Status> mutation) {
        var name = itemName(snapshot);
        if (Texts.isBlank(name)) {
            return Mono.empty();
        }
        var applied = new AtomicBoolean(false);
        return extensionOps.update(RewriteItem.class, name, current -> {
                applied.set(false);
                if (!allowedStates.contains(stateOf(current))) {
                    return;
                }
                mutation.accept(current.ensureStatus());
                applied.set(true);
            }, cn.litx.storagemigrator.model.ModelValidator::requireRewriteItem)
            .flatMap(updated -> applied.get()
                ? Mono.just(updated)
                : client.fetch(RewriteItem.class, name).defaultIfEmpty(updated));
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

    // ------------------------------------------------------------------ views/helpers

    public static boolean isRollbackConflict(RewriteItem item) {
        return stateOf(item) == RewriteItemState.ROLLBACK_CONFLICT;
    }

    public static RecordRef recordRef(RewriteItem item) {
        var spec = item == null ? null : item.getSpec();
        if (spec == null) {
            return null;
        }
        return new RecordRef(spec.getGroup() == null ? "" : spec.getGroup(),
            spec.getVersion(), spec.getKind(), spec.getName());
    }

    /** Conflict details for the {@code 409 migration.rollback.conflict} response. */
    public static List<Map<String, Object>> conflictDetails(RewriteItem item) {
        var details = new ArrayList<Map<String, Object>>();
        var conflict = item == null || item.getStatus() == null
            ? null : item.getStatus().getConflict();
        if (conflict == null || conflict.getFields() == null) {
            return details;
        }
        for (var field : conflict.getFields()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("path", field.getPath());
            entry.put("reason", field.getReason() == null ? null : field.getReason().name());
            entry.put("currentHash", field.getCurrentHash());
            entry.put("expectedHash", field.getExpectedHash());
            details.add(entry);
        }
        return details;
    }

    public static RewriteItemState stateOf(RewriteItem item) {
        if (item == null || item.getStatus() == null || item.getStatus().getState() == null) {
            return RewriteItemState.PENDING;
        }
        return item.getStatus().getState();
    }

    static String itemName(RewriteItem item) {
        return item == null || item.getMetadata() == null ? null : item.getMetadata().getName();
    }

    record ConflictField(String path, RewriteConflictReason reason, String currentHash,
        String expectedHash) {
    }

    record Evaluation(boolean allStrings, boolean allAfter, boolean allBefore,
        List<ConflictField> conflicts) {
    }
}
