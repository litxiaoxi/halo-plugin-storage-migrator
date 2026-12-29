package cn.litx.storagemigrator.scan;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.AttachmentPermalinks;
import cn.litx.storagemigrator.support.Texts;
import java.time.Instant;
import java.util.ArrayDeque;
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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Resolves attachment lineages from the URL history ledger. Effective URLs of
 * a selected old attachment include its own permalink/thumbnails plus
 * historical aliases of ancestor generations whose old attachment record no
 * longer exists. Same-lineage live attachments that were not selected never
 * participate in mapping.
 */
@Service
@RequiredArgsConstructor
public class AttachmentLineageService {

    public static final String SAME_LINEAGE_REASON =
        "同血统仍存活但未被选中，其 URL 不参与本次映射与改写";

    private final ReactiveExtensionClient client;
    private final AttachmentUrlService urlService;

    /** Lineage identifier of an attachment: lineage annotation or own name. */
    public static String lineageOf(Attachment attachment) {
        if (attachment == null) {
            return null;
        }
        var annotations = attachment.getMetadata() == null
            ? null : attachment.getMetadata().getAnnotations();
        if (annotations != null) {
            var lineage = annotations.get(MigrationConstants.ANNOTATION_LINEAGE);
            if (Texts.isNotBlank(lineage)) {
                return lineage;
            }
        }
        return attachment.getMetadata() == null ? null : attachment.getMetadata().getName();
    }

    /**
     * Builds the URL catalog for the selected old attachments.
     *
     * @param selected       selected old attachments
     * @param allAttachments all attachments, including terminating records
     */
    public Mono<UrlCatalog> buildCatalog(List<Attachment> selected,
        List<Attachment> allAttachments) {
        if (selected == null || selected.isEmpty()) {
            return Mono.just(UrlCatalog.empty());
        }
        var allByName = indexByName(allAttachments);
        var lineages = new LinkedHashSet<String>();
        for (var attachment : selected) {
            var lineage = lineageOf(attachment);
            if (Texts.isNotBlank(lineage)) {
                lineages.add(lineage);
            }
        }
        return loadLedgers(lineages)
            .flatMap(ledgers -> Flux.fromIterable(selected)
                .concatMap(attachment -> urlService.ownUrls(attachment)
                    .map(ownUrls -> resolveUrls(attachment, ownUrls, ledgers, allByName)))
                .collectList()
                .map(profiles -> {
                    var byAttachment = new LinkedHashMap<String, AttachmentUrls>();
                    for (var profile : profiles) {
                        byAttachment.put(profile.attachmentName(), profile);
                    }
                    var sameLineage = sameLineageLive(selected, allAttachments, ledgers);
                    return new UrlCatalog(byAttachment, sameLineage);
                }));
    }

    /**
     * Distinct non-blank lineages of the given attachments.
     */
    public static Set<String> lineagesOf(Iterable<Attachment> attachments) {
        var lineages = new LinkedHashSet<String>();
        if (attachments != null) {
            for (var attachment : attachments) {
                var lineage = lineageOf(attachment);
                if (Texts.isNotBlank(lineage)) {
                    lineages.add(lineage);
                }
            }
        }
        return lineages;
    }

    /**
     * Builds migration state views for the given candidates: lineage, live
     * same-lineage attachment names and latest job name from the ledger.
     */
    public Mono<Map<String, MigrationStateView>> migrationStates(List<Attachment> candidates,
        List<Attachment> allAttachments) {
        if (candidates == null || candidates.isEmpty()) {
            return Mono.just(Map.of());
        }
        return loadLedgers(lineagesOf(candidates))
            .map(ledgers -> migrationStates(candidates, allAttachments, ledgers));
    }

    /**
     * Builds migration state views using already loaded ledgers keyed by
     * lineage (or ledger name).
     */
    public Map<String, MigrationStateView> migrationStates(List<Attachment> candidates,
        List<Attachment> allAttachments, Map<String, AttachmentMigrationState> ledgers) {
        if (candidates == null || candidates.isEmpty()) {
            return Map.of();
        }
        var liveByLineage = liveNamesByLineage(allAttachments, ledgers);
        var result = new LinkedHashMap<String, MigrationStateView>();
        for (var attachment : candidates) {
            var name = attachmentName(attachment);
            var lineage = lineageOf(attachment);
            if (name == null) {
                continue;
            }
            var live = new ArrayList<>(liveByLineage.getOrDefault(lineage, List.of()));
            if (!live.contains(name) && !AttachmentAccessor.isTerminating(attachment)) {
                live.add(name);
            }
            live = new ArrayList<>(new LinkedHashSet<>(live));
            live.sort(Comparator.naturalOrder());
            var latestJob = latestJobName(ledgers.get(lineage));
            result.put(name, new MigrationStateView(lineage, live, latestJob));
        }
        return result;
    }

    private AttachmentUrls resolveUrls(Attachment attachment, List<String> ownUrls,
        Map<String, AttachmentMigrationState> ledgers, Map<String, Attachment> allByName) {
        var name = attachmentName(attachment);
        var lineage = lineageOf(attachment);
        var ledger = lineagesLedger(ledgers, lineage);
        var aliases = collectHistoricalAliases(name, ledger, allByName);
        var effective = new LinkedHashSet<String>();
        effective.addAll(ownUrls);
        effective.addAll(aliases);
        return new AttachmentUrls(name, lineage, ownUrls, aliases, new ArrayList<>(effective));
    }

    private AttachmentMigrationState lineagesLedger(Map<String, AttachmentMigrationState> ledgers,
        String lineage) {
        return lineage == null ? null : ledgers.get(lineage);
    }

    /**
     * Historical alias generations of every selected attachment: ancestor
     * generations along the source chain whose old attachment record is
     * missing or terminating, with their original permalink and thumbnails.
     * Same-lineage live attachments never appear here.
     */
    public Mono<Map<String, List<AliasGeneration>>> historicalAliases(
        List<Attachment> selected, List<Attachment> allAttachments) {
        if (selected == null || selected.isEmpty()) {
            return Mono.just(Map.of());
        }
        var allByName = indexByName(allAttachments);
        var lineages = new LinkedHashSet<String>();
        for (var attachment : selected) {
            var lineage = lineageOf(attachment);
            if (Texts.isNotBlank(lineage)) {
                lineages.add(lineage);
            }
        }
        return loadLedgers(lineages).map(ledgers -> {
            var result = new LinkedHashMap<String, List<AliasGeneration>>();
            for (var attachment : selected) {
                var name = attachmentName(attachment);
                if (Texts.isBlank(name)) {
                    continue;
                }
                var ledger = lineagesLedger(ledgers, lineageOf(attachment));
                result.put(name, collectAliasGenerations(name, ledger, allByName));
            }
            return result;
        });
    }

    /**
     * Walks the parent chain through ledger generations and collects source
     * URLs of ancestors whose old attachment record is missing or terminating.
     */
    private List<String> collectHistoricalAliases(String startAttachmentName,
        AttachmentMigrationState ledger, Map<String, Attachment> allByName) {
        var aliases = new LinkedHashSet<String>();
        for (var alias : collectAliasGenerations(startAttachmentName, ledger, allByName)) {
            if (Texts.isNotBlank(alias.sourcePermalink())) {
                aliases.add(alias.sourcePermalink());
            }
            aliases.addAll(AttachmentUrlService.nonBlankValues(alias.sourceThumbnails()));
        }
        return new ArrayList<>(aliases);
    }

    private List<AliasGeneration> collectAliasGenerations(String startAttachmentName,
        AttachmentMigrationState ledger, Map<String, Attachment> allByName) {
        if (ledger == null || ledger.getSpec() == null || ledger.getSpec().getGenerations() == null
            || Texts.isBlank(startAttachmentName)) {
            return List.of();
        }
        var byAttachment = new LinkedHashMap<String, List<AttachmentMigrationState.Generation>>();
        for (var generation : ledger.getSpec().getGenerations()) {
            if (generation == null || Texts.isBlank(generation.getAttachmentName())) {
                continue;
            }
            byAttachment.computeIfAbsent(generation.getAttachmentName(),
                ignored -> new ArrayList<>()).add(generation);
        }
        var aliases = new ArrayList<AliasGeneration>();
        var visited = new LinkedHashSet<String>();
        var queue = new ArrayDeque<String>();
        visited.add(startAttachmentName);
        queue.add(startAttachmentName);
        while (!queue.isEmpty()) {
            var current = queue.poll();
            var generations = byAttachment.get(current);
            if (generations == null) {
                continue;
            }
            for (var generation : generations) {
                var parent = generation.getSourceAttachmentName();
                if (Texts.isBlank(parent) || !visited.add(parent)) {
                    continue;
                }
                var parentAttachment = allByName.get(parent);
                boolean live = parentAttachment != null
                    && !AttachmentAccessor.isTerminating(parentAttachment);
                if (!live) {
                    var thumbnails = generation.getSourceThumbnails();
                    aliases.add(new AliasGeneration(
                        Texts.trimToNull(generation.getSourcePermalink()),
                        thumbnails == null || thumbnails.isEmpty()
                            ? Map.of() : new LinkedHashMap<>(thumbnails)));
                }
                queue.add(parent);
            }
        }
        return aliases;
    }

    private List<SameLineageLiveAttachment> sameLineageLive(List<Attachment> selected,
        List<Attachment> allAttachments, Map<String, AttachmentMigrationState> ledgers) {
        var selectedNames = new LinkedHashSet<String>();
        var selectedLineages = new LinkedHashSet<String>();
        for (var attachment : selected) {
            selectedNames.add(attachmentName(attachment));
            var lineage = lineageOf(attachment);
            if (Texts.isNotBlank(lineage)) {
                selectedLineages.add(lineage);
            }
        }
        var positionByName = new LinkedHashMap<String, Integer>();
        var liveByLineage = new LinkedHashMap<String, List<Attachment>>();
        var liveByName = new LinkedHashMap<String, Attachment>();
        if (allAttachments != null) {
            int position = 0;
            for (var candidate : allAttachments) {
                int index = position++;
                if (candidate == null || AttachmentAccessor.isTerminating(candidate)) {
                    continue;
                }
                var name = attachmentName(candidate);
                if (name == null) {
                    continue;
                }
                positionByName.putIfAbsent(name, index);
                liveByName.putIfAbsent(name, candidate);
                var lineage = lineageOf(candidate);
                if (Texts.isNotBlank(lineage)) {
                    liveByLineage.computeIfAbsent(lineage, ignored -> new ArrayList<>())
                        .add(candidate);
                }
            }
        }
        var result = new ArrayList<SameLineageLiveAttachment>();
        var seen = new LinkedHashSet<String>();
        for (var lineage : selectedLineages) {
            var ledgerNames = ledgerAttachmentNames(ledgers.get(lineage));
            var candidates = new ArrayList<Attachment>();
            var candidateNames = new LinkedHashSet<String>();
            for (var candidate : liveByLineage.getOrDefault(lineage, List.of())) {
                var name = attachmentName(candidate);
                if (name != null && candidateNames.add(name)) {
                    candidates.add(candidate);
                }
            }
            for (var name : ledgerNames) {
                if (candidateNames.contains(name)) {
                    continue;
                }
                var candidate = liveByName.get(name);
                if (candidate == null || lineage.equals(lineageOf(candidate))) {
                    continue;
                }
                candidateNames.add(name);
                candidates.add(candidate);
            }
            candidates.sort(Comparator.comparingInt(candidate ->
                positionByName.getOrDefault(attachmentName(candidate), Integer.MAX_VALUE)));
            for (var candidate : candidates) {
                var name = attachmentName(candidate);
                if (name == null || selectedNames.contains(name)) {
                    continue;
                }
                if (!seen.add(lineage + "\u0000" + name)) {
                    continue;
                }
                var permalink = AttachmentPermalinks.resolvePermalink(candidate);
                var policyName = candidate.getSpec() == null
                    ? null : candidate.getSpec().getPolicyName();
                result.add(new SameLineageLiveAttachment(name, lineage, policyName, permalink));
            }
        }
        return result;
    }

    private Map<String, List<String>> liveNamesByLineage(List<Attachment> allAttachments,
        Map<String, AttachmentMigrationState> ledgers) {
        var byLineage = new LinkedHashMap<String, LinkedHashSet<String>>();
        var liveByName = new LinkedHashMap<String, Attachment>();
        if (allAttachments != null) {
            for (var attachment : allAttachments) {
                if (attachment == null || AttachmentAccessor.isTerminating(attachment)) {
                    continue;
                }
                var name = attachmentName(attachment);
                if (name == null) {
                    continue;
                }
                liveByName.putIfAbsent(name, attachment);
                var lineage = lineageOf(attachment);
                if (Texts.isBlank(lineage)) {
                    continue;
                }
                byLineage.computeIfAbsent(lineage, ignored -> new LinkedHashSet<>()).add(name);
            }
        }
        if (ledgers != null) {
            for (var entry : ledgers.entrySet()) {
                var names = ledgerAttachmentNames(entry.getValue());
                if (names.isEmpty()) {
                    continue;
                }
                var live = byLineage.computeIfAbsent(entry.getKey(),
                    ignored -> new LinkedHashSet<>());
                for (var name : names) {
                    if (liveByName.containsKey(name)) {
                        live.add(name);
                    }
                }
            }
        }
        var result = new LinkedHashMap<String, List<String>>();
        byLineage.forEach((lineage, names) -> result.put(lineage, new ArrayList<>(names)));
        return result;
    }

    private static Set<String> ledgerAttachmentNames(AttachmentMigrationState ledger) {
        var names = new LinkedHashSet<String>();
        if (ledger == null || ledger.getSpec() == null
            || ledger.getSpec().getGenerations() == null) {
            return names;
        }
        for (var generation : ledger.getSpec().getGenerations()) {
            if (generation != null && Texts.isNotBlank(generation.getAttachmentName())) {
                names.add(generation.getAttachmentName());
            }
        }
        return names;
    }

    private static String latestJobName(AttachmentMigrationState ledger) {
        if (ledger == null || ledger.getSpec() == null
            || ledger.getSpec().getGenerations() == null) {
            return null;
        }
        String latestJob = null;
        Instant latestAt = null;
        for (var generation : ledger.getSpec().getGenerations()) {
            if (generation == null || Texts.isBlank(generation.getJobName())) {
                continue;
            }
            var createdAt = generation.getCreatedAt();
            if (latestJob == null
                || (createdAt != null && (latestAt == null || createdAt.isAfter(latestAt)))) {
                latestJob = generation.getJobName();
                latestAt = createdAt;
            }
        }
        return latestJob;
    }

    /**
     * Loads ledgers for the requested lineages with one fetch per lineage
     * (ledger metadata name equals the lineage), indexed by both metadata name
     * and spec lineage. Store errors propagate so callers can distinguish a
     * missing ledger from a failed read.
     */
    public Mono<Map<String, AttachmentMigrationState>> loadLedgers(
        Iterable<String> lineages) {
        var distinct = new LinkedHashSet<String>();
        if (lineages != null) {
            for (var lineage : lineages) {
                if (Texts.isNotBlank(lineage)) {
                    distinct.add(lineage);
                }
            }
        }
        if (distinct.isEmpty()) {
            return Mono.just(Map.of());
        }
        return Flux.fromIterable(distinct)
            .flatMapSequential(lineage -> client.fetch(AttachmentMigrationState.class, lineage)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty()), 8)
            .collectList()
            .map(optionals -> {
                var map = new LinkedHashMap<String, AttachmentMigrationState>();
                for (var optional : optionals) {
                    var ledger = optional.orElse(null);
                    if (ledger == null) {
                        continue;
                    }
                    var name = ledgerName(ledger);
                    var specLineage = specLineage(ledger);
                    if (name != null && distinct.contains(name)) {
                        map.put(name, ledger);
                    }
                    if (specLineage != null && distinct.contains(specLineage)) {
                        map.putIfAbsent(specLineage, ledger);
                    }
                    if (name != null && name.equals(specLineage)) {
                        map.putIfAbsent(name, ledger);
                    }
                }
                return map;
            });
    }

    private static String ledgerName(AttachmentMigrationState ledger) {
        if (ledger == null || ledger.getMetadata() == null) {
            return null;
        }
        return Texts.trimToNull(ledger.getMetadata().getName());
    }

    private static String specLineage(AttachmentMigrationState ledger) {
        if (ledger == null || ledger.getSpec() == null) {
            return null;
        }
        return Texts.trimToNull(ledger.getSpec().getLineage());
    }

    private static Map<String, Attachment> indexByName(List<Attachment> attachments) {
        var map = new LinkedHashMap<String, Attachment>();
        if (attachments != null) {
            for (var attachment : attachments) {
                var name = attachmentName(attachment);
                if (name != null) {
                    map.put(name, attachment);
                }
            }
        }
        return map;
    }

    private static String attachmentName(Attachment attachment) {
        return attachment == null || attachment.getMetadata() == null
            ? null : attachment.getMetadata().getName();
    }

    /** Effective URLs of one attachment. */
    public record AttachmentUrls(String attachmentName, String lineage, List<String> ownUrls,
        List<String> historicalAliasUrls, List<String> effectiveUrls) {
    }

    /**
     * Historical alias of a deleted ancestor generation: its original
     * permalink and thumbnails keyed by size.
     */
    public record AliasGeneration(String sourcePermalink,
        Map<String, String> sourceThumbnails) {
    }

    /** Same-lineage live attachment that was not selected. */
    public record SameLineageLiveAttachment(String attachmentName, String lineage,
        String policyName, String permalink) {
    }

    /** URL catalog of selected attachments. */
    public record UrlCatalog(Map<String, AttachmentUrls> byAttachment,
        List<SameLineageLiveAttachment> sameLineageLiveAttachments) {

        public static UrlCatalog empty() {
            return new UrlCatalog(Map.of(), List.of());
        }

        public Map<String, List<String>> effectiveUrlsByAttachment() {
            var map = new LinkedHashMap<String, List<String>>();
            byAttachment.forEach((name, urls) -> map.put(name, urls.effectiveUrls()));
            return map;
        }
    }

    /** Migration state overview of one attachment. */
    public record MigrationStateView(String lineage, List<String> liveSameLineageAttachmentNames,
        String latestJobName) {
    }
}
