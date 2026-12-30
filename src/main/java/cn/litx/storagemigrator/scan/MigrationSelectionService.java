package cn.litx.storagemigrator.scan;

import cn.litx.storagemigrator.match.UrlPatternBuilder;
import cn.litx.storagemigrator.policy.PolicyService;
import cn.litx.storagemigrator.policy.ResolvedPolicy;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.web.MigrationException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Shared request validation and resolution for precheck, preview and (later)
 * job creation: validates policy/attachment ownership, loads attachments and
 * their lineage-aware URL catalog, and rejects mapping conflicts.
 */
@Service
@RequiredArgsConstructor
public class MigrationSelectionService {

    private static final int ATTACHMENT_FETCH_CONCURRENCY = 8;

    private final ReactiveExtensionClient client;
    private final PolicyService policyService;
    private final AttachmentUrlService urlService;
    private final AttachmentLineageService lineageService;

    public Mono<Selection> resolve(String sourcePolicyName, String targetPolicyName,
        List<String> rawAttachmentNames) {
        return validatePolicyNames(sourcePolicyName, targetPolicyName)
            .flatMap(pair -> {
                if (rawAttachmentNames == null || rawAttachmentNames.isEmpty()) {
                    return Mono.<Selection>error(MigrationException.requestInvalid(
                        "attachmentNames", "must_not_be_empty"));
                }
                var unique = new java.util.LinkedHashSet<String>();
                for (var raw : rawAttachmentNames) {
                    var trimmed = Texts.trimToNull(raw);
                    if (trimmed == null) {
                        return Mono.<Selection>error(MigrationException.requestInvalid(
                            "attachmentNames", "contains_blank"));
                    }
                    unique.add(trimmed);
                }
                return resolvePolicies(pair, Flux.fromIterable(unique));
            });
    }

    /**
     * Resolves a selection whose attachment names are streamed from storage
     * (for example a finalized selection snapshot). Names are expected to be
     * unique; they are never materialized as a whole list here.
     */
    public Mono<Selection> resolveStreaming(String sourcePolicyName,
        String targetPolicyName, Flux<String> rawAttachmentNames) {
        return validatePolicyNames(sourcePolicyName, targetPolicyName)
            .flatMap(pair -> {
                if (rawAttachmentNames == null) {
                    return Mono.<Selection>error(MigrationException.requestInvalid(
                        "attachmentNames", "must_not_be_empty"));
                }
                var names = rawAttachmentNames.concatMap(raw -> {
                    var trimmed = Texts.trimToNull(raw);
                    return trimmed == null
                        ? Flux.<String>error(MigrationException.requestInvalid(
                            "attachmentNames", "contains_blank"))
                        : Flux.just(trimmed);
                });
                return resolvePolicies(pair, names);
            });
    }

    private Mono<PolicyPair> validatePolicyNames(String sourcePolicyName,
        String targetPolicyName) {
        var sourceName = Texts.trimToNull(sourcePolicyName);
        if (sourceName == null) {
            return Mono.error(MigrationException.requestInvalid(
                "sourcePolicyName", "must_not_be_blank"));
        }
        var targetName = Texts.trimToNull(targetPolicyName);
        if (targetName == null) {
            return Mono.error(MigrationException.requestInvalid(
                "targetPolicyName", "must_not_be_blank"));
        }
        if (sourceName.equals(targetName)) {
            return Mono.error(MigrationException.requestInvalid(
                "targetPolicyName", "must_differ_from_source"));
        }
        return Mono.just(new PolicyPair(sourceName, targetName));
    }

    private Mono<Selection> resolvePolicies(PolicyPair pair, Flux<String> attachmentNames) {
        return policyService.resolve(pair.sourceName())
            .flatMap(sourcePolicy -> policyService.resolve(pair.targetName())
                .flatMap(targetPolicy -> loadAttachments(attachmentNames)
                    .flatMap(attachments -> {
                        if (attachments.isEmpty()) {
                            return Mono.<Selection>error(MigrationException.requestInvalid(
                                "attachmentNames", "must_not_be_empty"));
                        }
                        return validateOwnership(attachments, pair.sourceName())
                            .then(urlService.listAllAttachments()
                                .flatMap(allAttachments -> lineageService
                                    .buildCatalog(attachments, allAttachments)
                                    .flatMap(catalog -> checkConflicts(catalog)
                                        .thenReturn(new Selection(
                                            pair.sourceName(), pair.targetName(),
                                            sourcePolicy, targetPolicy, attachments,
                                            allAttachments, catalog,
                                            new UrlPatternBuilder(urlService.siteOrigin()))))));
                    })));
    }

    private Mono<List<Attachment>> loadAttachments(Flux<String> names) {
        return names.flatMapSequential(name -> client.fetch(Attachment.class, name)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .map(optional -> new NamedAttachment(name, optional)),
            ATTACHMENT_FETCH_CONCURRENCY)
            .collectList()
            .flatMap(loaded -> {
                var attachments = new ArrayList<Attachment>(loaded.size());
                for (var entry : loaded) {
                    if (entry.optional().isEmpty()) {
                        return Mono.error(MigrationException.attachmentNotFound(
                            entry.name()));
                    }
                    attachments.add(entry.optional().get());
                }
                return Mono.just(attachments);
            });
    }

    private record PolicyPair(String sourceName, String targetName) {
    }

    private record NamedAttachment(String name, Optional<Attachment> optional) {
    }

    private Mono<Void> validateOwnership(List<Attachment> attachments, String sourcePolicyName) {
        var invalidNames = new ArrayList<String>();
        boolean anyMismatch = false;
        boolean anyTerminating = false;
        for (var attachment : attachments) {
            var name = attachment.getMetadata() == null
                ? null : attachment.getMetadata().getName();
            boolean terminating = AttachmentAccessor.isTerminating(attachment);
            var policyName = attachment.getSpec() == null
                ? null : attachment.getSpec().getPolicyName();
            boolean mismatch = !sourcePolicyName.equals(policyName);
            if (terminating || mismatch) {
                invalidNames.add(name);
                anyMismatch |= mismatch;
                anyTerminating |= terminating;
            }
        }
        if (invalidNames.isEmpty()) {
            return Mono.empty();
        }
        var reason = anyMismatch && anyTerminating
            ? "not_in_source_policy_and_terminating"
            : mismatchReason(anyMismatch);
        return Mono.error(MigrationException.attachmentNotInSourcePolicy(invalidNames, reason));
    }

    private static String mismatchReason(boolean mismatch) {
        return mismatch ? "not_in_source_policy" : "terminating";
    }

    private Mono<Void> checkConflicts(AttachmentLineageService.UrlCatalog catalog) {
        Map<String, String> lineageByAttachment = new java.util.LinkedHashMap<>();
        catalog.byAttachment().forEach((name, urls) -> lineageByAttachment.put(name, urls.lineage()));
        var conflicts = MappingConflictDetector.detect(
            catalog.effectiveUrlsByAttachment(), lineageByAttachment,
            new UrlPatternBuilder(urlService.siteOrigin()));
        if (conflicts.isEmpty()) {
            return Mono.empty();
        }
        return Mono.error(MigrationException.mappingConflict(
            MappingConflictDetector.toDetails(conflicts)));
    }

    /**
     * Resolved and validated selection shared by precheck and preview.
     */
    public record Selection(String sourcePolicyName, String targetPolicyName,
        ResolvedPolicy sourcePolicy, ResolvedPolicy targetPolicy,
        List<Attachment> attachments, List<Attachment> allAttachments,
        AttachmentLineageService.UrlCatalog catalog, UrlPatternBuilder patternBuilder) {

        public Map<String, List<String>> effectiveUrlsByAttachment() {
            return catalog.effectiveUrlsByAttachment();
        }
    }
}
