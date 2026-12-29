package cn.litx.storagemigrator.policy;

import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.web.MigrationException;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Resolves storage policies together with their ConfigMap configuration into
 * sanitized summaries. Raw configuration JSON is never exposed.
 */
@Service
@RequiredArgsConstructor
public class PolicyService {

    public static final String LOCAL_TEMPLATE = "local";

    private static final Sort BY_NAME = Sort.by(Sort.Order.asc("metadata.name"));

    private final ReactiveExtensionClient client;

    /** Lists all storage policies as sanitized summaries, ordered by name. */
    public Mono<List<PolicySummary>> listSummaries() {
        return client.listAll(Policy.class, ListOptions.builder().build(), BY_NAME)
            .concatMap(policy -> resolve(policy).map(ResolvedPolicy::summary))
            .sort(Comparator.comparing(PolicySummary::getName,
                Comparator.nullsLast(String::compareTo)))
            .collectList();
    }

    /** Fetches and resolves a policy; missing policy yields 404 policy.notFound. */
    public Mono<ResolvedPolicy> resolve(String policyName) {
        if (Texts.isBlank(policyName)) {
            return Mono.error(MigrationException.policyNotFound(policyName));
        }
        return client.fetch(Policy.class, policyName)
            .switchIfEmpty(Mono.error(MigrationException.policyNotFound(policyName)))
            .flatMap(this::resolve);
    }

    /** Resolves an already fetched policy together with its ConfigMap. */
    public Mono<ResolvedPolicy> resolve(Policy policy) {
        var spec = policy.getSpec();
        var configMapName = spec == null ? null : spec.getConfigMapName();
        Mono<Optional<ConfigMap>> configMapMono;
        if (Texts.isBlank(configMapName)) {
            configMapMono = Mono.just(Optional.empty());
        } else {
            configMapMono = client.fetch(ConfigMap.class, configMapName)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty());
        }
        return configMapMono.map(optional -> build(policy, optional.orElse(null)));
    }

    static ResolvedPolicy build(Policy policy, ConfigMap configMap) {
        var spec = policy.getSpec();
        var displayName = spec == null ? null : spec.getDisplayName();
        var templateName = spec == null ? null : spec.getTemplateName();
        var configMapName = spec == null ? null : Texts.trimToNull(spec.getConfigMapName());
        var parsed = PolicyConfigParser.parse(configMapName, configMap);
        var summary = new PolicySummary(
            policy.getMetadata() == null ? null : policy.getMetadata().getName(),
            displayName,
            templateName,
            configMapName,
            validatorSource(templateName, parsed),
            hasRestrictions(templateName, parsed),
            parsed.valid() ? parsed.constraints().copy() : new cn.litx.storagemigrator.model.PolicyConstraints());
        return new ResolvedPolicy(policy, summary, parsed);
    }

    public static String validatorSource(String templateName, ParsedPolicyConfig config) {
        if (!config.valid()) {
            return PolicySummary.VALIDATOR_NONE;
        }
        if (LOCAL_TEMPLATE.equalsIgnoreCase(Texts.trimToNull(templateName))) {
            return PolicySummary.VALIDATOR_LOCAL;
        }
        return config.hasRestrictions()
            ? PolicySummary.VALIDATOR_INFERRED : PolicySummary.VALIDATOR_NONE;
    }

    public static boolean hasRestrictions(String templateName, ParsedPolicyConfig config) {
        if (!config.valid()) {
            return false;
        }
        if (LOCAL_TEMPLATE.equalsIgnoreCase(Texts.trimToNull(templateName))) {
            // The local handler always enforces the 255-byte upload file name limit.
            return true;
        }
        return config.hasRestrictions();
    }
}
