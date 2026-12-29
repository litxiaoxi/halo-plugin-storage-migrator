package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.support.SharedStorageObjectMatcher;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Append-only URL history ledger ({@code AttachmentMigrationState}). Nodes
 * are idempotent per {@code jobName + sourceAttachmentName} so one job item
 * owns at most one generation (a retried item replaces its earlier node) and
 * are never removed.
 */
@Service
@RequiredArgsConstructor
public class UrlLedgerService {

    private static final int MAX_ATTEMPTS = 5;

    private static final Set<String> LOCATION_ANNOTATION_KEYS = locationAnnotationKeys();

    private final ReactiveExtensionClient client;

    public Mono<AttachmentMigrationState> appendGeneration(String lineage,
        AttachmentMigrationState.Generation generation) {
        if (Texts.isBlank(lineage) || generation == null) {
            return Mono.error(new IllegalArgumentException("lineage and generation are required"));
        }
        return Mono.defer(() -> client.fetch(AttachmentMigrationState.class, lineage)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(existing -> {
                    if (existing.isEmpty()) {
                        var state = newLedger(lineage, generation);
                        ModelValidator.requireLedger(state);
                        return client.create(state);
                    }
                    var state = existing.get();
                    var spec = state.ensureSpec();
                    var generations = spec.getGenerations() == null
                        ? new ArrayList<AttachmentMigrationState.Generation>()
                        : new ArrayList<>(spec.getGenerations());
                    for (int i = 0; i < generations.size(); i++) {
                        var node = generations.get(i);
                        if (!sameGenerationSlot(node, generation)) {
                            continue;
                        }
                        if (Texts.isNotBlank(generation.getAttachmentName())
                            && generation.getAttachmentName()
                                .equals(node.getAttachmentName())) {
                            return Mono.just(state);
                        }
                        // Same item retried with a freshly uploaded attachment:
                        // keep a single node per job item, newest transfer wins.
                        generations.set(i, generation);
                        spec.setGenerations(generations);
                        ModelValidator.requireLedger(state);
                        return client.update(state);
                    }
                    generations.add(generation);
                    spec.setGenerations(generations);
                    ModelValidator.requireLedger(state);
                    return client.update(state);
                }))
            .retryWhen(Retry.max(MAX_ATTEMPTS - 1)
                .filter(error -> ErrorClassification.isOptimisticConflict(error)
                    || ErrorClassification.isDuplicate(error)));
    }

    /**
     * Whether an existing node occupies the same job item slot as the
     * incoming generation. Matching prefers {@code jobName + sourceAttachmentName};
     * nodes without a source attachment fall back to the new attachment name.
     */
    private static boolean sameGenerationSlot(AttachmentMigrationState.Generation node,
        AttachmentMigrationState.Generation incoming) {
        if (node == null || incoming == null || Texts.isBlank(incoming.getJobName())
            || !incoming.getJobName().equals(node.getJobName())) {
            return false;
        }
        var source = Texts.trimToNull(incoming.getSourceAttachmentName());
        if (source != null) {
            return source.equals(node.getSourceAttachmentName());
        }
        return Texts.isNotBlank(incoming.getAttachmentName())
            && incoming.getAttachmentName().equals(node.getAttachmentName());
    }

    private static AttachmentMigrationState newLedger(String lineage,
        AttachmentMigrationState.Generation generation) {
        var state = new AttachmentMigrationState();
        var metadata = new Metadata();
        metadata.setName(lineage);
        state.setMetadata(metadata);
        var spec = state.ensureSpec();
        spec.setLineage(lineage);
        var generations = new ArrayList<AttachmentMigrationState.Generation>();
        generations.add(generation);
        spec.setGenerations(generations);
        return state;
    }

    /**
     * Marks every generation created by the job as revoked while keeping the
     * nodes in place (lineage parent chain). Idempotent per job name.
     * Returns the number of generations newly revoked.
     */
    @SuppressWarnings("deprecation")
    public Mono<Integer> revokeJobGenerations(String jobName) {
        if (Texts.isBlank(jobName)) {
            return Mono.just(0);
        }
        return client.list(AttachmentMigrationState.class, state -> true,
                Comparator.comparing(state -> state.getMetadata() == null
                    || state.getMetadata().getName() == null
                    ? "" : state.getMetadata().getName()))
            .concatMap(state -> revokeInLedger(state, jobName))
            .filter(Boolean::booleanValue)
            .count()
            .map(count -> count.intValue());
    }

    private Mono<Boolean> revokeInLedger(AttachmentMigrationState snapshot, String jobName) {
        var name = snapshot.getMetadata() == null ? null : snapshot.getMetadata().getName();
        if (Texts.isBlank(name)) {
            return Mono.just(false);
        }
        return Mono.defer(() -> client.fetch(AttachmentMigrationState.class, name))
            .flatMap(state -> {
                var spec = state.ensureSpec();
                var generations = spec.getGenerations();
                if (generations == null) {
                    return Mono.just(false);
                }
                var now = Times.now();
                boolean changed = false;
                for (var node : generations) {
                    if (node != null && jobName.equals(node.getJobName())
                        && !Boolean.TRUE.equals(node.getRevoked())) {
                        node.setRevoked(true);
                        node.setRevokedAt(now);
                        changed = true;
                    }
                }
                if (!changed) {
                    return Mono.just(false);
                }
                ModelValidator.requireLedger(state);
                return client.update(state).thenReturn(true);
            })
            .defaultIfEmpty(false)
            .retryWhen(Retry.max(MAX_ATTEMPTS - 1)
                .filter(ErrorClassification::isOptimisticConflict));
    }

    /**
     * Extracts only explicit storage-location annotations written by the
     * target handler; business and plugin annotations are never recorded.
     */
    public static Map<String, String> locationAnnotations(Attachment attachment) {
        if (attachment == null || attachment.getMetadata() == null
            || attachment.getMetadata().getAnnotations() == null) {
            return null;
        }
        var annotations = attachment.getMetadata().getAnnotations();
        var result = new LinkedHashMap<String, String>();
        for (var key : LOCATION_ANNOTATION_KEYS) {
            var value = annotations.get(key);
            if (Texts.isNotBlank(value)) {
                result.put(key, value);
            }
        }
        return result.isEmpty() ? null : result;
    }

    private static Set<String> locationAnnotationKeys() {
        var keys = new LinkedHashSet<String>(SharedStorageObjectMatcher.SINGLE_LOCATION_KEYS);
        for (var group : SharedStorageObjectMatcher.COMPOSITE_LOCATION_KEYS) {
            keys.addAll(group);
        }
        return Set.copyOf(keys);
    }

    /** Convenience for tests and callers building the generation node. */
    public static List<AttachmentMigrationState.Generation> generationsOf(
        AttachmentMigrationState state) {
        if (state == null || state.getSpec() == null
            || state.getSpec().getGenerations() == null) {
            return List.of();
        }
        return state.getSpec().getGenerations();
    }
}
