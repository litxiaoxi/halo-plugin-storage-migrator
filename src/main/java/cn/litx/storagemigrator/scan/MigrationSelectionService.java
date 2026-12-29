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

    private final ReactiveExtensionClient client;
    private final PolicyService policyService;
    private final AttachmentUrlService urlService;
    private final AttachmentLineageService lineageService;

    public Mono<Selection> resolve(String sourcePolicyName, String targetPolicyName,
        List<String> rawAttachmentNames) {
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
        if (rawAttachmentNames == null || rawAttachmentNames.isEmpty()) {
            return Mono.error(MigrationException.requestInvalid(
                "attachmentNames", "must_not_be_empty"));
        }
        var names = new ArrayList<String>();
        for (var raw : rawAttachmentNames) {
            var trimmed = Texts.trimToNull(raw);
            if (trimmed == null) {
                return Mono.error(MigrationException.requestInvalid(
                    "attachmentNames", "contains_blank"));
            }
            if (!names.contains(trimmed)) {
                names.add(trimmed);
            }
        }
        return policyService.resolve(sourceName)
            .flatMap(sourcePolicy -> policyService.resolve(targetName)
                .flatMap(targetPolicy -> loadAttachments(names)
                    .flatMap(attachments -> validateOwnership(attachments, sourceName)
                        .then(urlService.listAllAttachments()
                            .flatMap(allAttachments -> lineageService
                                .buildCatalog(attachments, allAttachments)
                                .flatMap(catalog -> checkConflicts(catalog)
                                    .thenReturn(new Selection(
                                        sourceName, targetName, sourcePolicy, targetPolicy,
                                        attachments, allAttachments, catalog,
                                        new UrlPatternBuilder(urlService.siteOrigin())))))))));
    }

    private Mono<List<Attachment>> loadAttachments(List<String> names) {
        return Flux.fromIterable(names)
            .concatMap(name -> client.fetch(Attachment.class, name)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty()))
            .collectList()
            .flatMap(optionals -> {
                var attachments = new ArrayList<Attachment>();
                for (int i = 0; i < optionals.size(); i++) {
                    var attachment = optionals.get(i).orElse(null);
                    if (attachment == null) {
                        return Mono.error(MigrationException.attachmentNotFound(names.get(i)));
                    }
                    attachments.add(attachment);
                }
                return Mono.just(attachments);
            });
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
