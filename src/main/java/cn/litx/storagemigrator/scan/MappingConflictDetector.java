package cn.litx.storagemigrator.scan;

import cn.litx.storagemigrator.match.UrlPatternBuilder;
import cn.litx.storagemigrator.support.Texts;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Detects data anomalies where one effective old URL (permalink, thumbnail
 * or eligible historical alias) maps to multiple candidate attachments.
 */
public final class MappingConflictDetector {

    private MappingConflictDetector() {
    }

    /**
     * @param effectiveUrlsByAttachment old attachment name to its effective URLs
     * @param builder                   URL normalizer bound to the site origin
     * @return conflicts ordered by old URL; empty when none
     */
    public static List<MappingConflict> detect(
        Map<String, ? extends Collection<String>> effectiveUrlsByAttachment,
        UrlPatternBuilder builder) {
        return detect(effectiveUrlsByAttachment, Map.of(), builder);
    }

    /**
     * Detects mapping conflicts while treating attachments that belong to the
     * same lineage as equivalent: they are branches of the same content, so a
     * shared historical alias URL is not a conflict.
     *
     * @param lineageByAttachment attachment name to lineage identifier
     */
    public static List<MappingConflict> detect(
        Map<String, ? extends Collection<String>> effectiveUrlsByAttachment,
        Map<String, String> lineageByAttachment,
        UrlPatternBuilder builder) {
        if (effectiveUrlsByAttachment == null || effectiveUrlsByAttachment.isEmpty()) {
            return List.of();
        }
        var owners = new TreeMap<String, Set<String>>();
        for (var entry : effectiveUrlsByAttachment.entrySet()) {
            var attachmentName = entry.getKey();
            if (Texts.isBlank(attachmentName) || entry.getValue() == null) {
                continue;
            }
            for (var raw : entry.getValue()) {
                if (Texts.isBlank(raw)) {
                    continue;
                }
                var canonical = builder.canonicalize(raw);
                if (Texts.isBlank(canonical)) {
                    continue;
                }
                owners.computeIfAbsent(canonical, ignored -> new LinkedHashSet<>())
                    .add(attachmentName);
            }
        }
        var conflicts = new ArrayList<MappingConflict>();
        for (var entry : owners.entrySet()) {
            if (entry.getValue().size() <= 1) {
                continue;
            }
            if (sharesSingleLineage(entry.getValue(), lineageByAttachment)) {
                continue;
            }
            var names = new ArrayList<>(entry.getValue());
            names.sort(Comparator.naturalOrder());
            conflicts.add(new MappingConflict(entry.getKey(), names));
        }
        return conflicts;
    }

    static boolean sharesSingleLineage(Collection<String> attachmentNames,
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

    /** Converts conflicts to the API {@code details.conflicts} structure. */
    public static List<Map<String, Object>> toDetails(List<MappingConflict> conflicts) {
        var details = new ArrayList<Map<String, Object>>();
        for (var conflict : conflicts) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("oldUrl", conflict.oldUrl());
            item.put("attachmentNames", conflict.attachmentNames());
            details.add(item);
        }
        return details;
    }

    public record MappingConflict(String oldUrl, List<String> attachmentNames) {
    }
}
