package cn.litx.storagemigrator.job;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.ErrorInfo;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.ModelValidator;
import cn.litx.storagemigrator.model.PolicyRecheck;
import cn.litx.storagemigrator.model.PolicyRecheckState;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.policy.PolicyCompatibilityService;
import cn.litx.storagemigrator.policy.PolicyService;
import cn.litx.storagemigrator.policy.PrecheckReason;
import cn.litx.storagemigrator.policy.ResolvedPolicy;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Pre-transfer target policy recheck. Compares current Policy/ConfigMap
 * versions with the snapshot recorded at job creation; any change triggers a
 * full compatibility recheck. The result is persisted to
 * {@code status.policyRecheck} as the idempotency marker for recovery.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PolicyRecheckService {

    public static final String FALLBACK_CODE = PrecheckReason.POLICY_CONFIG_INVALID;

    private final ReactiveExtensionClient client;
    private final PolicyService policyService;
    private final PolicyCompatibilityService compatibilityService;
    private final ExtensionOps extensionOps;

    /**
     * Ensures the job's policy recheck is persisted and, when it failed,
     * marks the affected pending items FAILED.
     */
    public Mono<MigrationJob> ensureRechecked(String jobName) {
        return client.fetch(MigrationJob.class, jobName)
            .switchIfEmpty(Mono.error(() -> new IllegalStateException(
                "MigrationJob not found: " + jobName)))
            .flatMap(job -> {
                if (job.getStatus() == null || job.getStatus().getPhase() != JobPhase.RUNNING) {
                    return Mono.just(job);
                }
                var existing = job.getStatus().getPolicyRecheck();
                if (existing != null && existing.getState() != null
                    && existing.getState() != PolicyRecheckState.PENDING) {
                    return extensionOps.listItems(jobName)
                        .flatMap(items -> applyFailures(items, existing))
                        .thenReturn(job);
                }
                return performRecheck(job, jobName)
                    .flatMap(updated -> extensionOps.listItems(jobName)
                        .flatMap(items -> applyFailures(
                            items, updated.getStatus().getPolicyRecheck()))
                        .thenReturn(updated));
            });
    }

    private Mono<MigrationJob> performRecheck(MigrationJob job, String jobName) {
        var spec = job.getSpec();
        var snapshot = spec == null ? null : spec.getTargetPolicySnapshot();
        var targetPolicyName = spec == null ? null : spec.getTargetPolicyName();
        Mono<Optional<Policy>> policyMono = Texts.isBlank(targetPolicyName)
            ? Mono.just(Optional.empty())
            : client.fetch(Policy.class, targetPolicyName)
                .map(Optional::of).defaultIfEmpty(Optional.empty());
        return policyMono.flatMap(maybePolicy -> {
            var policy = maybePolicy.orElse(null);
            var configMapName = policy != null && policy.getSpec() != null
                && Texts.isNotBlank(policy.getSpec().getConfigMapName())
                ? Texts.trimToNull(policy.getSpec().getConfigMapName())
                : (snapshot == null ? null : snapshot.getConfigMapName());
            Mono<Optional<ConfigMap>> configMono = Texts.isBlank(configMapName)
                ? Mono.just(Optional.empty())
                : client.fetch(ConfigMap.class, configMapName)
                    .map(Optional::of).defaultIfEmpty(Optional.empty());
            return configMono.flatMap(maybeConfig -> {
                var configMap = maybeConfig.orElse(null);
                Long policyVersion = policy == null || policy.getMetadata() == null
                    ? null : policy.getMetadata().getVersion();
                Long configVersion = configMap == null || configMap.getMetadata() == null
                    ? null : configMap.getMetadata().getVersion();
                boolean unchanged = policy != null && configMap != null && snapshot != null
                    && Objects.equals(snapshot.getPolicyVersion(), policyVersion)
                    && Objects.equals(snapshot.getConfigMapVersion(), configVersion);
                if (unchanged) {
                    return persistRecheck(job, new PolicyRecheck(PolicyRecheckState.PASSED,
                        Times.now(), policyVersion, configVersion, List.of()));
                }
                return resolveLatest(policy)
                    .flatMap(resolved -> buildFailures(jobName, resolved.orElse(null)))
                    .flatMap(failures -> {
                        var state = failures.isEmpty()
                            ? PolicyRecheckState.PASSED : PolicyRecheckState.FAILED;
                        var recheck = new PolicyRecheck(state, Times.now(),
                            policyVersion, configVersion, failures);
                        return persistRecheck(job, recheck);
                    });
            });
        });
    }

    private Mono<Optional<ResolvedPolicy>> resolveLatest(Policy policy) {
        if (policy == null) {
            return Mono.just(Optional.empty());
        }
        return policyService.resolve(policy)
            .map(Optional::of)
            .onErrorResume(error -> {
                log.warn("Failed to resolve target policy during recheck: {}",
                    ErrorClassification.safeReason(error));
                return Mono.just(Optional.empty());
            });
    }

    private Mono<List<PolicyRecheck.Failure>> buildFailures(String jobName,
        ResolvedPolicy targetPolicy) {
        return extensionOps.listItems(jobName).flatMap(items ->
            Flux.fromIterable(items)
                .concatMap(item -> fetchOptionalAttachment(item)
                    .map(attachment -> Optional.ofNullable(
                        failureFor(item, targetPolicy, attachment)))
                    .defaultIfEmpty(Optional.empty()))
                .filter(Optional::isPresent)
                .map(Optional::get)
                .collectList());
    }

    private Mono<Attachment> fetchOptionalAttachment(MigrationItem item) {
        var name = item.getSpec() == null ? null : item.getSpec().getAttachmentName();
        if (Texts.isBlank(name)) {
            return Mono.empty();
        }
        return client.fetch(Attachment.class, name)
            .onErrorResume(error -> Mono.empty());
    }

    private PolicyRecheck.Failure failureFor(MigrationItem item, ResolvedPolicy targetPolicy,
        Attachment attachment) {
        var reasons = compatibilityService.check(attachment, targetPolicy);
        if (reasons.isEmpty()) {
            return null;
        }
        var attachmentName = item.getSpec() == null ? null : item.getSpec().getAttachmentName();
        return new PolicyRecheck.Failure(attachmentName, formatReasons(reasons));
    }

    static String formatReasons(List<PrecheckReason> reasons) {
        if (reasons == null || reasons.isEmpty()) {
            return FALLBACK_CODE;
        }
        var code = Texts.defaultIfBlank(reasons.get(0).getCode(), FALLBACK_CODE);
        var messages = new ArrayList<String>();
        for (var reason : reasons) {
            if (Texts.isNotBlank(reason.getMessage())) {
                messages.add(reason.getMessage());
            }
        }
        if (messages.isEmpty()) {
            return code;
        }
        return code + ": " + String.join("；", messages);
    }

    private Mono<MigrationJob> persistRecheck(MigrationJob job, PolicyRecheck recheck) {
        var jobName = job.getMetadata() == null ? null : job.getMetadata().getName();
        return extensionOps.update(MigrationJob.class, jobName, current -> {
            var status = current.ensureStatus();
            status.setPolicyRecheck(recheck);
        }, ModelValidator::requireJob);
    }

    private Mono<Void> applyFailures(List<MigrationItem> items, PolicyRecheck recheck) {
        if (recheck == null || recheck.getState() != PolicyRecheckState.FAILED
            || recheck.getFailures() == null || recheck.getFailures().isEmpty()
            || items == null || items.isEmpty()) {
            return Mono.empty();
        }
        return Flux.fromIterable(recheck.getFailures())
            .concatMap(failure -> {
                var item = findPendingItem(items, failure.getAttachmentName());
                if (item == null || item.getMetadata() == null) {
                    return Mono.empty();
                }
                var parsed = parseReason(failure.getReason());
                return extensionOps.update(MigrationItem.class, item.getMetadata().getName(),
                        current -> {
                            var status = current.ensureStatus();
                            if (status.getUploadState() != null
                                && status.getUploadState() != UploadState.PENDING) {
                                return;
                            }
                            status.setUploadState(UploadState.FAILED);
                            status.setError(ErrorInfo.of(parsed.code(), parsed.message()));
                        }, ModelValidator::requireItem)
                    .then();
            })
            .then();
    }

    private static MigrationItem findPendingItem(List<MigrationItem> items, String attachmentName) {
        for (var item : items) {
            if (item.getSpec() != null
                && Objects.equals(item.getSpec().getAttachmentName(), attachmentName)
                && (item.getStatus() == null
                    || item.getStatus().getUploadState() == null
                    || item.getStatus().getUploadState() == UploadState.PENDING)) {
                return item;
            }
        }
        return null;
    }

    static ParsedReason parseReason(String reason) {
        if (Texts.isBlank(reason)) {
            return new ParsedReason(FALLBACK_CODE, "目标策略复检未通过");
        }
        var separator = reason.indexOf(": ");
        if (separator > 0) {
            var code = reason.substring(0, separator).strip();
            var message = reason.substring(separator + 2).strip();
            if (!code.isEmpty()) {
                return new ParsedReason(code, message.isEmpty() ? code : message);
            }
        }
        return new ParsedReason(FALLBACK_CODE, reason);
    }

    record ParsedReason(String code, String message) {
    }
}
