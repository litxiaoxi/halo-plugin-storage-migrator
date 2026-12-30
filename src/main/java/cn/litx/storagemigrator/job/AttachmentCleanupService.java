package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.model.OldAttachmentCleanupState;
import cn.litx.storagemigrator.model.TargetCleanupState;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.SharedStorageObjectMatcher;
import cn.litx.storagemigrator.support.Texts;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.attachment.endpoint.AttachmentHandler;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Queries;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

/**
 * Deletes a failed/unwanted new attachment record and waits for Halo's
 * {@code AttachmentReconciler} finalizer flow to remove the record and clean
 * the target storage object.
 *
 * <p>Deleting is never attempted when the target policy, its ConfigMap or any
 * attachment handler is unavailable: Halo's reconciler would swallow the
 * missing-policy error and delete the record while leaving the object behind,
 * so the item is marked {@code FAILED} with {@code TARGET_POLICY_MISSING}.
 */
@Slf4j
@Service
public class AttachmentCleanupService {

    public static final Duration FINALIZER_WAIT = Duration.ofSeconds(30);
    public static final Duration DELETE_WAIT = Duration.ofSeconds(30);
    public static final Duration POLL_INTERVAL = Duration.ofMillis(500);
    public static final String TARGET_POLICY_MISSING = "TARGET_POLICY_MISSING";
    public static final String OLD_POLICY_MISSING = "OLD_POLICY_MISSING";
    public static final String SHARED_OBJECT_CHECK_FAILED = "shared_object_check_failed";
    public static final String DELETE_TIMEOUT = "delete_timeout";

    private final ReactiveExtensionClient client;
    private final AttachmentService attachmentService;
    private final ExtensionGetter extensionGetter;
    private final Timings timings;

    @Autowired
    public AttachmentCleanupService(ReactiveExtensionClient client,
        AttachmentService attachmentService, ExtensionGetter extensionGetter) {
        this(client, attachmentService, extensionGetter,
            new Timings(FINALIZER_WAIT, DELETE_WAIT, POLL_INTERVAL));
    }

    AttachmentCleanupService(ReactiveExtensionClient client,
        AttachmentService attachmentService, ExtensionGetter extensionGetter, Timings timings) {
        this.client = client;
        this.attachmentService = attachmentService;
        this.extensionGetter = extensionGetter;
        this.timings = timings;
    }

    /**
     * Cleans up a new attachment record idempotently. Record absence at any
     * point is normalized to {@code CLEANED}. Always performs the shared
     * storage object check first so no deletion path can skip it; when the
     * shared status cannot be confirmed the attachment is retained and
     * reported as {@code FAILED} with
     * {@code SHARED_OBJECT_CHECK_FAILED}.
     */
    public Mono<CleanupResult> cleanupNewAttachment(String targetPolicyName,
        String newAttachmentName) {
        return cleanupNewAttachmentChecked(targetPolicyName, newAttachmentName);
    }

    /**
     * Cleans a new attachment like {@link #cleanupNewAttachment} after first
     * checking whether another attachment of the same policy and template points
     * at the same storage object (implementation §6.4). A shared object is
     * retained and reported as {@code RETAINED_SHARED_OBJECT}. When the shared
     * status cannot be confirmed the attachment is retained and reported as
     * {@code FAILED} with {@code SHARED_OBJECT_CHECK_FAILED}.
     */
    public Mono<CleanupResult> cleanupNewAttachmentChecked(String targetPolicyName,
        String newAttachmentName) {
        return cleanupNewAttachmentChecked(targetPolicyName, newAttachmentName, null);
    }

    /**
     * Same as {@link #cleanupNewAttachmentChecked(String, String)} but reuses
     * the pass-scoped {@code sharedCache} so the policy attachment index is
     * loaded once per cleanup pass instead of once per attachment.
     */
    public Mono<CleanupResult> cleanupNewAttachmentChecked(String targetPolicyName,
        String newAttachmentName, SharedObjectCache sharedCache) {
        if (Texts.isBlank(newAttachmentName)) {
            return Mono.just(new CleanupResult(TargetCleanupState.NONE, null));
        }
        return fetchOptional(newAttachmentName)
            .flatMap(existing -> {
                if (existing.isEmpty()) {
                    return Mono.just(cleaned());
                }
                var attachment = existing.get();
                return checkSharedStorageObject(targetPolicyName, attachment, sharedCache)
                    .flatMap(decision -> {
                        if (decision == SharedCheck.UNKNOWN) {
                            return Mono.just(new CleanupResult(
                                TargetCleanupState.FAILED, SHARED_OBJECT_CHECK_FAILED));
                        }
                        if (decision == SharedCheck.SHARED) {
                            return Mono.just(new CleanupResult(
                                TargetCleanupState.RETAINED_SHARED_OBJECT, null));
                        }
                        return cleanupExisting(targetPolicyName, attachment,
                            TARGET_POLICY_MISSING);
                    });
            });
    }

    /**
     * Cleans up an old attachment record idempotently for {@code DELETE_OLD}
     * flows (implementation §6.4): record absence is normalized to
     * {@code DELETED}, a shared storage object is retained, a missing source
     * policy/ConfigMap/handler is reported as {@code CLEANUP_FAILED} with
     * {@code OLD_POLICY_MISSING} without attempting deletion, otherwise the
     * record is deleted after ensuring the {@code attachment-manager} finalizer
     * and waiting for disappearance. Reference scans are performed by callers.
     */
    public Mono<OldCleanupResult> cleanupOldAttachmentChecked(String sourcePolicyName,
        String oldAttachmentName) {
        return cleanupOldAttachmentChecked(sourcePolicyName, oldAttachmentName, null);
    }

    /**
     * Same as {@link #cleanupOldAttachmentChecked(String, String)} but reuses
     * the pass-scoped {@code sharedCache} so the policy attachment index is
     * loaded once per cleanup pass instead of once per attachment.
     */
    public Mono<OldCleanupResult> cleanupOldAttachmentChecked(String sourcePolicyName,
        String oldAttachmentName, SharedObjectCache sharedCache) {
        if (Texts.isBlank(oldAttachmentName)) {
            return Mono.just(new OldCleanupResult(OldAttachmentCleanupState.DELETED, null));
        }
        return fetchOptional(oldAttachmentName)
            .flatMap(existing -> {
                if (existing.isEmpty()) {
                    return Mono.just(new OldCleanupResult(
                        OldAttachmentCleanupState.DELETED, null));
                }
                var attachment = existing.get();
                return checkSharedStorageObject(sourcePolicyName, attachment, sharedCache)
                    .flatMap(decision -> {
                        if (decision == SharedCheck.UNKNOWN) {
                            return Mono.just(new OldCleanupResult(
                                OldAttachmentCleanupState.CLEANUP_FAILED,
                                SHARED_OBJECT_CHECK_FAILED));
                        }
                        if (decision == SharedCheck.SHARED) {
                            return Mono.just(new OldCleanupResult(
                                OldAttachmentCleanupState.RETAINED_SHARED_OBJECT, null));
                        }
                        return targetPolicyAvailable(sourcePolicyName)
                            .flatMap(available -> {
                                if (!available) {
                                    return Mono.just(new OldCleanupResult(
                                        OldAttachmentCleanupState.CLEANUP_FAILED,
                                        OLD_POLICY_MISSING));
                                }
                                return cleanupExisting(sourcePolicyName, attachment,
                                    OLD_POLICY_MISSING)
                                    .map(result -> result.state() == TargetCleanupState.CLEANED
                                        ? new OldCleanupResult(
                                            OldAttachmentCleanupState.DELETED, null)
                                        : new OldCleanupResult(
                                            OldAttachmentCleanupState.CLEANUP_FAILED,
                                            result.error()));
                            });
                    });
            });
    }

    private Mono<CleanupResult> cleanupExisting(String policyName, Attachment attachment,
        String missingPolicyError) {
        var name = attachment.getMetadata().getName();
        return targetPolicyAvailable(policyName)
            .flatMap(available -> {
                if (!available) {
                    return Mono.just(new CleanupResult(
                        TargetCleanupState.FAILED, missingPolicyError));
                }
                return waitForFinalizer(name, deadline(timings.finalizerWait()))
                    .flatMap(wait -> {
                        if (!wait.recordExists()) {
                            return Mono.just(cleaned());
                        }
                        if (!wait.hasFinalizer()) {
                            log.warn("Attachment {} had no finalizer after {}ms, "
                                    + "invoking handler delete before record deletion",
                                name, timings.finalizerWait().toMillis());
                            return attachmentService.delete(wait.attachment())
                                .onErrorResume(error -> {
                                    log.warn("Fallback handler delete for attachment {} "
                                            + "failed: {}", name,
                                        ErrorClassification.safeReason(error));
                                    return Mono.empty();
                                })
                                .then(deleteRecordAndWait(name));
                        }
                        return deleteRecordAndWait(name);
                    });
            });
    }

    /**
     * Checks other attachments of the same policy for a shared storage object
     * using explicit location annotations only (implementation §6.4).
     */
    public Mono<Boolean> sharedStorageObject(String targetPolicyName, Attachment attachment) {
        return sharedStorageObject(targetPolicyName, attachment, null);
    }

    /**
     * Same as {@link #sharedStorageObject(String, Attachment)} but reuses the
     * pass-scoped {@code sharedCache}. Attachments without any usable location
     * annotation are never shared and skip the policy lookup entirely.
     */
    public Mono<Boolean> sharedStorageObject(String targetPolicyName, Attachment attachment,
        SharedObjectCache sharedCache) {
        if (Texts.isBlank(targetPolicyName) || attachment == null
            || !SharedStorageObjectMatcher.hasLocationInfo(attachment)) {
            return Mono.just(false);
        }
        var cache = sharedCache == null ? newSharedObjectCache() : sharedCache;
        return cache.isShared(targetPolicyName, attachment);
    }

    /** Creates a per-pass cache of policy attachment location indices. */
    public SharedObjectCache newSharedObjectCache() {
        return new SharedObjectCache();
    }

    /**
     * Evaluates the shared storage object check, mapping load/listing failures
     * to {@link SharedCheck#UNKNOWN}. Failures are never collapsed into an
     * empty index because callers must retain the attachment when sharing
     * cannot be ruled out.
     */
    private Mono<SharedCheck> checkSharedStorageObject(String policyName, Attachment attachment,
        SharedObjectCache sharedCache) {
        return sharedStorageObject(policyName, attachment, sharedCache)
            .map(shared -> shared ? SharedCheck.SHARED : SharedCheck.NOT_SHARED)
            .onErrorResume(error -> {
                log.warn("Shared storage object check failed for attachment {} on policy {}: {}",
                    AttachmentAccessor.nameOf(attachment), policyName,
                    ErrorClassification.safeReason(error));
                return Mono.just(SharedCheck.UNKNOWN);
            });
    }

    private Mono<SharedObjectIndex> loadSharedObjectIndex(String policyName) {
        return client.fetch(Policy.class, policyName)
            .map(policy -> policy.getSpec() == null
                || policy.getSpec().getTemplateName() == null
                ? "" : policy.getSpec().getTemplateName().trim())
            .defaultIfEmpty("")
            .flatMap(templateName -> {
                if (Texts.isBlank(templateName)) {
                    return Mono.just(SharedObjectIndex.empty());
                }
                var options = ListOptions.builder()
                    .fieldQuery(Queries.equal("spec.policyName", policyName))
                    .build();
                return client.listAll(Attachment.class, options,
                        Sort.by(Sort.Order.asc("metadata.name")))
                    .filter(other -> other.getMetadata() != null
                        && Texts.isNotBlank(other.getMetadata().getName())
                        && other.getSpec() != null
                        && policyName.equals(other.getSpec().getPolicyName()))
                    .collectList()
                    .map(attachments -> SharedObjectIndex.build(policyName, templateName,
                        attachments));
            });
    }

    /**
     * Pass-scoped cache of per-policy attachment location indices. Each policy
     * is listed at most once per cleanup pass and shared by all items.
     */
    public final class SharedObjectCache {

        private final Map<String, Mono<SharedObjectIndex>> indices = new ConcurrentHashMap<>();

        private SharedObjectCache() {
        }

        Mono<Boolean> isShared(String policyName, Attachment attachment) {
            return index(policyName)
                .map(index -> index.isShared(policyName, attachment));
        }

        private Mono<SharedObjectIndex> index(String policyName) {
            return indices.computeIfAbsent(policyName,
                key -> loadSharedObjectIndex(key).cache());
        }
    }

    private enum SharedCheck {
        SHARED,
        NOT_SHARED,
        UNKNOWN
    }

    /** Indexed location signatures of all attachments of one policy. */
    private static final class SharedObjectIndex {

        private static final SharedObjectIndex EMPTY =
            new SharedObjectIndex(null, null, Map.of());

        private final String policyName;
        private final String templateName;
        private final Map<String, Set<String>> namesBySignature;

        private SharedObjectIndex(String policyName, String templateName,
            Map<String, Set<String>> namesBySignature) {
            this.policyName = policyName;
            this.templateName = templateName;
            this.namesBySignature = namesBySignature;
        }

        static SharedObjectIndex empty() {
            return EMPTY;
        }

        static SharedObjectIndex build(String policyName, String templateName,
            List<Attachment> attachments) {
            var namesBySignature = new HashMap<String, Set<String>>();
            for (var attachment : attachments) {
                var name = AttachmentAccessor.nameOf(attachment);
                if (Texts.isBlank(name)) {
                    continue;
                }
                var ref = SharedStorageObjectMatcher.StorageObjectRef.of(policyName,
                    templateName, attachment);
                for (var signature : SharedStorageObjectMatcher.locationSignatures(ref)) {
                    namesBySignature.computeIfAbsent(signature, ignored -> new HashSet<>())
                        .add(name);
                }
            }
            return new SharedObjectIndex(policyName, templateName, namesBySignature);
        }

        boolean isShared(String policy, Attachment attachment) {
            if (templateName == null || !policy.equals(policyName)) {
                return false;
            }
            var selfName = AttachmentAccessor.nameOf(attachment);
            var ref = SharedStorageObjectMatcher.StorageObjectRef.of(policyName, templateName,
                attachment);
            for (var signature : SharedStorageObjectMatcher.locationSignatures(ref)) {
                var names = namesBySignature.get(signature);
                if (names == null || names.isEmpty()) {
                    continue;
                }
                if (names.size() > 1 || !names.contains(selfName)) {
                    return true;
                }
            }
            return false;
        }
    }

    private Mono<CleanupResult> deleteRecordAndWait(String name) {
        return Mono.defer(() -> fetchOptional(name)
                .flatMap(existing -> {
                    if (existing.isEmpty()) {
                        return Mono.just(true);
                    }
                    var attachment = existing.get();
                    if (AttachmentAccessor.isTerminating(attachment)) {
                        return Mono.just(true);
                    }
                    return client.delete(attachment).thenReturn(true);
                }))
            .retryWhen(Retry.max(2).filter(ErrorClassification::isOptimisticConflict))
            .flatMap(ignored -> waitForDisappearance(name, deadline(timings.deleteWait())))
            .onErrorResume(error -> Mono.just(new CleanupResult(TargetCleanupState.FAILED,
                "delete_failed: " + ErrorClassification.safeReason(error))));
    }

    private Mono<CleanupResult> waitForDisappearance(String name, long deadlineNanos) {
        return fetchOptional(name).flatMap(existing -> {
            if (existing.isEmpty()) {
                return Mono.just(cleaned());
            }
            if (System.nanoTime() >= deadlineNanos) {
                return Mono.just(new CleanupResult(TargetCleanupState.FAILED, DELETE_TIMEOUT));
            }
            return Mono.delay(timings.pollInterval())
                .then(waitForDisappearance(name, deadlineNanos));
        });
    }

    private Mono<FinalizerWait> waitForFinalizer(String name, long deadlineNanos) {
        return fetchOptional(name).flatMap(existing -> {
            if (existing.isEmpty()) {
                return Mono.just(new FinalizerWait(false, false, null));
            }
            var attachment = existing.get();
            if (hasAttachmentManagerFinalizer(attachment)) {
                return Mono.just(new FinalizerWait(true, true, attachment));
            }
            if (System.nanoTime() >= deadlineNanos) {
                return Mono.just(new FinalizerWait(true, false, attachment));
            }
            return Mono.delay(timings.pollInterval())
                .then(waitForFinalizer(name, deadlineNanos));
        });
    }

    /** Checks whether target policy, ConfigMap and at least one handler exist. */
    public Mono<Boolean> targetPolicyAvailable(String targetPolicyName) {
        if (Texts.isBlank(targetPolicyName)) {
            return Mono.just(false);
        }
        return client.fetch(run.halo.app.core.extension.attachment.Policy.class, targetPolicyName)
            .flatMap(policy -> {
                var spec = policy.getSpec();
                var configMapName = spec == null ? null : Texts.trimToNull(spec.getConfigMapName());
                var templateName = spec == null ? null : Texts.trimToNull(spec.getTemplateName());
                if (configMapName == null || templateName == null) {
                    return Mono.just(false);
                }
                return client.fetch(ConfigMap.class, configMapName)
                    .flatMap(configMap -> hasAnyHandler())
                    .defaultIfEmpty(false);
            })
            .defaultIfEmpty(false)
            .onErrorResume(error -> {
                log.warn("Failed to check target policy availability: {}",
                    ErrorClassification.safeReason(error));
                return Mono.just(false);
            });
    }

    private Mono<Boolean> hasAnyHandler() {
        return extensionGetter.getExtensions(AttachmentHandler.class)
            .hasElements()
            .defaultIfEmpty(false);
    }

    private Mono<Optional<Attachment>> fetchOptional(String name) {
        return client.fetch(Attachment.class, name)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty());
    }

    private static boolean hasAttachmentManagerFinalizer(Attachment attachment) {
        if (attachment == null || attachment.getMetadata() == null
            || attachment.getMetadata().getFinalizers() == null) {
            return false;
        }
        return attachment.getMetadata().getFinalizers()
            .contains(MigrationConstants.FINALIZER_ATTACHMENT_MANAGER);
    }

    private static long deadline(Duration duration) {
        return System.nanoTime() + duration.toNanos();
    }

    private static CleanupResult cleaned() {
        return new CleanupResult(TargetCleanupState.CLEANED, null);
    }

    private record FinalizerWait(boolean recordExists, boolean hasFinalizer,
        Attachment attachment) {
    }

    record Timings(Duration finalizerWait, Duration deleteWait, Duration pollInterval) {
    }

    /** Cleanup conclusion for a new attachment. */
    public record CleanupResult(TargetCleanupState state, String error) {
    }

    /** Cleanup conclusion for an old attachment. */
    public record OldCleanupResult(OldAttachmentCleanupState state, String error) {
    }
}
