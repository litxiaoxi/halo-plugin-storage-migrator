package cn.litx.storagemigrator.rewrite;

import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.job.JobStatusCalculator;
import cn.litx.storagemigrator.match.UrlMatcher;
import cn.litx.storagemigrator.match.UrlPattern;
import cn.litx.storagemigrator.match.UrlPatternBuilder;
import cn.litx.storagemigrator.match.UrlReplacement;
import cn.litx.storagemigrator.match.UrlReplacer;
import cn.litx.storagemigrator.model.RewriteMappingEntry;
import cn.litx.storagemigrator.model.SourceSnapshot;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.scan.AttachmentLineageService;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.support.Texts;
import java.net.URI;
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
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Builds the frozen URL mapping of a migration job (implementation §5.1):
 * selected TRANSFERRED old attachments' own permalink and same-size
 * thumbnails map to the new attachment URLs; historical aliases of ancestor
 * generations whose old record no longer exists map to the new URL as well.
 * Same-lineage live attachments that were not selected never participate;
 * identical old/new URLs are excluded; chained replacement is impossible
 * because only old URLs are patterns.
 *
 * <p>Conflicts (one old URL mapping to multiple new URLs) are detected before
 * any record is rewritten and returned instead of a mapping.
 */
@Service
@RequiredArgsConstructor
public class RewriteMappingBuilder {

    private final ReactiveExtensionClient client;
    private final AttachmentUrlService urlService;
    private final AttachmentLineageService lineageService;

    public Mono<MappingResult> build(List<MigrationItem> items) {
        var transferred = new ArrayList<MigrationItem>();
        if (items != null) {
            for (var item : items) {
                if (JobStatusCalculator.stateOf(item) == UploadState.TRANSFERRED
                    && item.getStatus() != null
                    && Texts.isNotBlank(item.getStatus().getNewPermalink())) {
                    transferred.add(item);
                }
            }
        }
        if (transferred.isEmpty()) {
            return Mono.just(new MappingResult(List.of(), List.of()));
        }
        return loadSelectedAttachments(transferred)
            .flatMap(selected -> urlService.listAllAttachments()
                .flatMap(allAttachments -> lineageService
                    .historicalAliases(selected, allAttachments)
                    .map(aliases -> assemble(transferred, selected, aliases))));
    }

    private static Map<String, String> lineagesByAttachment(List<Attachment> attachments) {
        var map = new LinkedHashMap<String, String>();
        if (attachments == null) {
            return map;
        }
        for (var attachment : attachments) {
            var name = attachment == null || attachment.getMetadata() == null
                ? null : attachment.getMetadata().getName();
            var lineage = AttachmentLineageService.lineageOf(attachment);
            if (Texts.isNotBlank(name) && Texts.isNotBlank(lineage)) {
                map.put(name, lineage);
            }
        }
        return map;
    }

    private Mono<List<Attachment>> loadSelectedAttachments(List<MigrationItem> items) {
        return Flux.fromIterable(items)
            .concatMap(item -> {
                var attachmentName = item.getSpec() == null
                    ? null : item.getSpec().getAttachmentName();
                if (Texts.isBlank(attachmentName)) {
                    return Mono.just(syntheticAttachment(null));
                }
                return client.fetch(Attachment.class, attachmentName)
                    .map(Optional::of)
                    .defaultIfEmpty(Optional.empty())
                    .map(optional -> optional.orElseGet(
                        () -> syntheticAttachment(attachmentName)));
            })
            .collectList();
    }

    private static Attachment syntheticAttachment(String name) {
        var attachment = new Attachment();
        if (name != null) {
            var metadata = new Metadata();
            metadata.setName(name);
            attachment.setMetadata(metadata);
        }
        return attachment;
    }

    private MappingResult assemble(List<MigrationItem> transferred, List<Attachment> selected,
        Map<String, List<AttachmentLineageService.AliasGeneration>> aliasesByAttachment) {
        var builder = patternBuilder(urlService.siteOrigin());
        var lineageByAttachment = lineagesByAttachment(selected);
        var rawEntries = new ArrayList<RewriteMappingEntry>();
        for (var item : transferred) {
            var spec = item.getSpec();
            var status = item.getStatus();
            if (spec == null || status == null) {
                continue;
            }
            var attachmentName = spec.getAttachmentName();
            var newPermalink = Texts.trimToNull(status.getNewPermalink());
            var newAttachmentName = Texts.trimToNull(status.getNewAttachmentName());
            if (Texts.isBlank(attachmentName) || newPermalink == null) {
                continue;
            }
            var newThumbnails = status.getNewThumbnails() == null
                ? Map.<String, String>of() : status.getNewThumbnails();
            var snapshot = spec.getSourceSnapshot();
            if (snapshot != null) {
                addUrls(rawEntries, builder, snapshot.getPermalink(), snapshot.getThumbnails(),
                    newPermalink, newThumbnails, attachmentName, newAttachmentName);
            }
            var aliases = aliasesByAttachment.getOrDefault(attachmentName, List.of());
            for (var alias : aliases) {
                addUrls(rawEntries, builder, alias.sourcePermalink(), alias.sourceThumbnails(),
                    newPermalink, newThumbnails, attachmentName, newAttachmentName);
            }
        }
        return resolve(rawEntries, builder, lineageByAttachment);
    }

    private void addUrls(List<RewriteMappingEntry> entries, UrlPatternBuilder builder,
        String oldPermalink, Map<String, String> oldThumbnails, String newPermalink,
        Map<String, String> newThumbnails, String attachmentName, String newAttachmentName) {
        addEntry(entries, builder, oldPermalink, newPermalink, attachmentName, newAttachmentName);
        if (oldThumbnails == null) {
            return;
        }
        for (var entry : oldThumbnails.entrySet()) {
            var oldUrl = Texts.trimToNull(entry.getValue());
            if (oldUrl == null) {
                continue;
            }
            var size = entry.getKey();
            var sameSize = size == null ? null : Texts.trimToNull(newThumbnails.get(size));
            var target = sameSize != null ? sameSize : newPermalink;
            addEntry(entries, builder, oldUrl, target, attachmentName, newAttachmentName);
        }
    }

    private void addEntry(List<RewriteMappingEntry> entries, UrlPatternBuilder builder,
        String oldUrl, String newUrl, String attachmentName, String newAttachmentName) {
        var oldTrimmed = Texts.trimToNull(oldUrl);
        var newTrimmed = Texts.trimToNull(newUrl);
        if (oldTrimmed == null || newTrimmed == null) {
            return;
        }
        if (oldTrimmed.equals(newTrimmed)) {
            return;
        }
        var oldCanonical = builder.canonicalize(oldTrimmed);
        var newCanonical = builder.canonicalize(newTrimmed);
        if (oldCanonical != null && oldCanonical.equals(newCanonical)) {
            return;
        }
        entries.add(new RewriteMappingEntry(oldTrimmed, newTrimmed, attachmentName,
            newAttachmentName));
    }

    private MappingResult resolve(List<RewriteMappingEntry> rawEntries,
        UrlPatternBuilder builder, Map<String, String> lineageByAttachment) {
        var targetsByOld = new LinkedHashMap<String, Map<String, Set<String>>>();
        for (var entry : rawEntries) {
            var oldCanonical = canonicalKey(builder, entry.getOldUrl());
            var newCanonical = canonicalKey(builder, entry.getNewUrl());
            targetsByOld.computeIfAbsent(oldCanonical, ignored -> new LinkedHashMap<>())
                .computeIfAbsent(newCanonical, ignored -> new LinkedHashSet<>())
                .add(entry.getAttachmentName());
        }
        var conflicts = new ArrayList<MappingConflict>();
        for (var entry : targetsByOld.entrySet()) {
            if (entry.getValue().size() <= 1) {
                continue;
            }
            var names = new LinkedHashSet<String>();
            for (var set : entry.getValue().values()) {
                names.addAll(set);
            }
            if (sharesSingleLineage(names, lineageByAttachment)) {
                continue;
            }
            var sorted = new ArrayList<>(names);
            sorted.sort(Comparator.naturalOrder());
            conflicts.add(new MappingConflict(entry.getKey(), sorted));
        }
        if (!conflicts.isEmpty()) {
            return new MappingResult(List.of(), conflicts);
        }
        var resolved = new LinkedHashMap<String, RewriteMappingEntry>();
        for (var entry : rawEntries) {
            var oldCanonical = canonicalKey(builder, entry.getOldUrl());
            var existing = resolved.get(oldCanonical);
            if (existing == null || preferEntry(entry, existing, builder)) {
                resolved.put(oldCanonical, entry);
            }
        }
        return new MappingResult(new ArrayList<>(resolved.values()), List.of());
    }

    private static boolean sharesSingleLineage(Set<String> attachmentNames,
        Map<String, String> lineageByAttachment) {
        if (attachmentNames == null || attachmentNames.isEmpty()
            || lineageByAttachment == null || lineageByAttachment.isEmpty()) {
            return false;
        }
        String lineage = null;
        for (var name : attachmentNames) {
            var current = lineageByAttachment.get(name);
            if (Texts.isBlank(current)) {
                return false;
            }
            if (lineage == null) {
                lineage = current;
            } else if (!lineage.equals(current)) {
                return false;
            }
        }
        return lineage != null;
    }

    /** Deterministic choice for same-lineage duplicate attachments. */
    private static boolean preferEntry(RewriteMappingEntry candidate,
        RewriteMappingEntry current, UrlPatternBuilder builder) {
        var byAttachment = compareNullsLast(candidate.getAttachmentName(),
            current.getAttachmentName());
        if (byAttachment != 0) {
            return byAttachment < 0;
        }
        return compareNullsLast(canonicalKey(builder, candidate.getNewUrl()),
            canonicalKey(builder, current.getNewUrl())) < 0;
    }

    private static int compareNullsLast(String left, String right) {
        if (left == null) {
            return right == null ? 0 : 1;
        }
        if (right == null) {
            return -1;
        }
        return left.compareTo(right);
    }

    private static String canonicalKey(UrlPatternBuilder builder, String url) {
        var canonical = builder.canonicalize(url);
        return canonical == null || canonical.isBlank() ? url : canonical;
    }

    // ------------------------------------------------------------------ pattern helpers

    public static UrlPatternBuilder patternBuilder(Optional<URI> siteOrigin) {
        return new UrlPatternBuilder(siteOrigin);
    }

    /** Builds matcher patterns (old URL surfaces) for a frozen mapping. */
    public static List<UrlPattern> patterns(List<RewriteMappingEntry> entries,
        UrlPatternBuilder builder) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        var patterns = new LinkedHashMap<String, UrlPattern>();
        for (var entry : entries) {
            if (entry == null || Texts.isBlank(entry.getOldUrl())) {
                continue;
            }
            for (var form : builder.surfaceForms(entry.getOldUrl())) {
                if (Texts.isBlank(form.surface())) {
                    continue;
                }
                var key = form.surface() + "\u0000" + entry.getAttachmentName();
                patterns.putIfAbsent(key, new UrlPattern(form.surface(), form.canonicalUrl(),
                    entry.getAttachmentName(), form.encoding()));
            }
        }
        return new ArrayList<>(patterns.values());
    }

    public static UrlMatcher matcher(List<RewriteMappingEntry> entries,
        UrlPatternBuilder builder) {
        return UrlMatcher.of(patterns(entries, builder), attachmentRenames(entries));
    }

    public static UrlReplacer replacer(List<RewriteMappingEntry> entries,
        UrlPatternBuilder builder) {
        if (entries == null || entries.isEmpty()) {
            return UrlReplacer.empty();
        }
        var replacements = new ArrayList<UrlReplacement>(entries.size());
        for (var entry : entries) {
            if (entry == null) {
                continue;
            }
            replacements.add(new UrlReplacement(entry.getOldUrl(), entry.getNewUrl(),
                entry.getAttachmentName()));
        }
        return UrlReplacer.of(builder, replacements, attachmentRenames(entries));
    }

    /**
     * Old-attachment-name to new-attachment-name renames derived from the
     * frozen mapping entries; first mapping wins.
     */
    public static Map<String, String> attachmentRenames(List<RewriteMappingEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return Map.of();
        }
        var renames = new LinkedHashMap<String, String>();
        for (var entry : entries) {
            if (entry == null) {
                continue;
            }
            var oldName = Texts.trimToNull(entry.getAttachmentName());
            var newName = Texts.trimToNull(entry.getNewAttachmentName());
            if (oldName != null && newName != null && !oldName.equals(newName)) {
                renames.putIfAbsent(oldName, newName);
            }
        }
        return renames;
    }

    /** Conversion of conflicts to the API {@code details.conflicts} structure. */
    public static List<Map<String, Object>> toConflictDetails(List<MappingConflict> conflicts) {
        var details = new ArrayList<Map<String, Object>>();
        for (var conflict : conflicts) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("oldUrl", conflict.oldUrl());
            item.put("attachmentNames", conflict.attachmentNames());
            details.add(item);
        }
        return details;
    }

    public record MappingResult(List<RewriteMappingEntry> entries,
        List<MappingConflict> conflicts) {

        public boolean hasConflict() {
            return conflicts != null && !conflicts.isEmpty();
        }
    }

    public record MappingConflict(String oldUrl, List<String> attachmentNames) {
    }
}
