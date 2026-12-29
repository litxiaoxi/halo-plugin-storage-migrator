package cn.litx.storagemigrator.scan;

import cn.litx.storagemigrator.match.AttachmentRenames;
import cn.litx.storagemigrator.match.MatchStats;
import cn.litx.storagemigrator.match.UrlMatcher;
import cn.litx.storagemigrator.support.AvatarReferences;
import cn.litx.storagemigrator.support.HaloJson;
import cn.litx.storagemigrator.support.Texts;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure, read-only traversal of extension record JSON to find rewriteable
 * string fields referencing old attachment URLs.
 *
 * <p>Field paths use JSON Pointer syntax. Identity and concurrency fields are
 * skipped and object keys are never rewritten. Special structures:
 * Snapshot {@code spec.rawPatch}/{@code spec.contentPatch} (full content or
 * line-level diff arrays) and nested JSON strings are handled structurally.
 */
public final class RecordContentScanner {

    private static final int MAX_JSON_DEPTH = 8;

    private static final Set<String> SKIPPED_ROOT_KEYS = Set.of("apiVersion", "kind");

    private static final Set<String> SKIPPED_METADATA_KEYS = Set.of(
        "name", "generateName", "creationTimestamp", "deletionTimestamp",
        "version", "finalizers", "ownerReferences");

    private static final Set<String> SNAPSHOT_PATCH_FIELDS = Set.of("rawPatch", "contentPatch");

    private static final String KEEP_RAW_ANNOTATION = "content.halo.run/keep-raw";

    private RecordContentScanner() {
    }

    /** Scans one record data map and returns all field hits. */
    public static List<FieldHit> scan(Map<String, Object> data, UrlMatcher matcher) {
        if (data == null || matcher == null || matcher.isEmpty()) {
            return List.of();
        }
        var hits = new ArrayList<FieldHit>();
        boolean snapshot = isSnapshot(data);
        boolean keepRaw = snapshot && "true".equalsIgnoreCase(annotation(data, KEEP_RAW_ANNOTATION));
        boolean user = AvatarReferences.isUserRecord(data);
        walkMap(data, "", hits, matcher, snapshot, keepRaw, false, user,
            matcher.attachmentRenames());
        return hits;
    }

    /** Extracts a display-only label when the record carries a common one. */
    public static String extractDisplayLabel(Map<String, Object> data) {
        var label = firstNonBlankString(data, List.of(
            List.of("spec", "title"), List.of("spec", "displayName")));
        return Texts.trimToNull(label);
    }

    /** Extracts a display-only page address when the record carries one. */
    public static String extractPermalink(Map<String, Object> data) {
        var permalink = firstNonBlankString(data, List.of(
            List.of("status", "permalink"), List.of("spec", "permalink")));
        return Texts.trimToNull(permalink);
    }

    /** True when the record is a content.halo.run/v1alpha1 Snapshot. */
    public static boolean isSnapshot(Map<String, Object> data) {
        if (data == null) {
            return false;
        }
        var apiVersion = data.get("apiVersion");
        var kind = data.get("kind");
        return "content.halo.run/v1alpha1".equals(apiVersion) && "Snapshot".equals(kind);
    }

    private static void walkMap(Map<?, ?> map, String path, List<FieldHit> hits,
        UrlMatcher matcher, boolean snapshot, boolean keepRaw, boolean inMetadata,
        boolean user, Map<String, String> attachmentRenames) {
        for (var entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                continue;
            }
            if (path.isEmpty() && SKIPPED_ROOT_KEYS.contains(key)) {
                continue;
            }
            if (inMetadata && SKIPPED_METADATA_KEYS.contains(key)) {
                continue;
            }
            var childPath = path + "/" + escapePointerToken(key);
            boolean childInMetadata = path.isEmpty() && "metadata".equals(key);
            var value = entry.getValue();
            if (value instanceof Map<?, ?> childMap) {
                walkMap(childMap, childPath, hits, matcher, snapshot, keepRaw, childInMetadata,
                    user, attachmentRenames);
            } else if (value instanceof List<?> list) {
                walkList(list, childPath, hits, matcher, snapshot, keepRaw);
            } else if (value instanceof String string) {
                if (user && "/metadata/annotations".equals(path)
                    && AvatarReferences.isAvatarAnnotation(key)) {
                    if (AttachmentRenames.renamed(attachmentRenames, string) != null) {
                        hits.add(new FieldHit(childPath, List.of(string), 1));
                    }
                } else if (snapshot && path.equals("/spec")
                    && SNAPSHOT_PATCH_FIELDS.contains(key)) {
                    scanSnapshotPatch(string, keepRaw, childPath, hits, matcher);
                } else {
                    scanStringValue(string, childPath, hits, matcher, 0);
                }
            }
        }
    }

    private static void walkList(List<?> list, String path, List<FieldHit> hits,
        UrlMatcher matcher, boolean snapshot, boolean keepRaw) {
        for (int i = 0; i < list.size(); i++) {
            var childPath = path + "/" + i;
            var value = list.get(i);
            if (value instanceof Map<?, ?> childMap) {
                walkMap(childMap, childPath, hits, matcher, snapshot, keepRaw, false, false,
                    Map.of());
            } else if (value instanceof List<?> childList) {
                walkList(childList, childPath, hits, matcher, snapshot, keepRaw);
            } else if (value instanceof String string) {
                scanStringValue(string, childPath, hits, matcher, 0);
            }
        }
    }

    /**
     * Scans a regular string value: nested JSON objects/arrays are traversed
     * recursively (path stays on the outer field), plain text is matched
     * directly.
     */
    private static void scanStringValue(String value, String path, List<FieldHit> hits,
        UrlMatcher matcher, int depth) {
        if (Texts.isBlank(value)) {
            return;
        }
        if (depth < MAX_JSON_DEPTH && looksLikeJsonContainer(value)) {
            var node = tryParse(value);
            if (node != null && (node.isObject() || node.isArray())) {
                var stats = new MatchStatsAccumulator();
                scanJsonNode(node, matcher, depth + 1, stats);
                if (stats.replacements > 0) {
                    hits.add(new FieldHit(path, new ArrayList<>(stats.attachmentNames),
                        stats.replacements));
                }
                return;
            }
        }
        var stats = matcher.count(value);
        if (stats.matched()) {
            hits.add(new FieldHit(path, new ArrayList<>(stats.byAttachment().keySet()),
                stats.replacements()));
        }
    }

    /** Recursively scans string values inside a parsed nested JSON tree. */
    private static void scanJsonNode(JsonNode node, UrlMatcher matcher, int depth,
        MatchStatsAccumulator accumulator) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isTextual()) {
            var text = node.asText();
            if (depth < MAX_JSON_DEPTH && looksLikeJsonContainer(text)) {
                var nested = tryParse(text);
                if (nested != null && (nested.isObject() || nested.isArray())) {
                    scanJsonNode(nested, matcher, depth + 1, accumulator);
                    return;
                }
            }
            accumulator.add(matcher.count(text));
            return;
        }
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                scanJsonNode(fields.next().getValue(), matcher, depth, accumulator);
            }
            return;
        }
        if (node.isArray()) {
            for (var element : node) {
                scanJsonNode(element, matcher, depth, accumulator);
            }
        }
    }

    /**
     * Scans Snapshot {@code rawPatch}/{@code contentPatch}: base content is
     * plain text; non-base line-level diff arrays are traversed structurally
     * only through {@code source.lines}/{@code target.lines}.
     */
    private static void scanSnapshotPatch(String value, boolean keepRaw, String path,
        List<FieldHit> hits, UrlMatcher matcher) {
        if (Texts.isBlank(value)) {
            return;
        }
        if (!keepRaw) {
            var node = tryParse(value);
            if (node != null && node.isArray()) {
                var accumulator = new MatchStatsAccumulator();
                if (scanDiffArray(node, matcher, accumulator)) {
                    if (accumulator.replacements > 0) {
                        hits.add(new FieldHit(path, new ArrayList<>(accumulator.attachmentNames),
                            accumulator.replacements));
                    }
                    return;
                }
            }
        }
        var stats = matcher.count(value);
        if (stats.matched()) {
            hits.add(new FieldHit(path, new ArrayList<>(stats.byAttachment().keySet()),
                stats.replacements()));
        }
    }

    /**
     * Validates and scans a line-level diff array. Returns false when the
     * value is not a recognized diff structure (caller falls back to plain
     * text scanning).
     */
    private static boolean scanDiffArray(JsonNode array, UrlMatcher matcher,
        MatchStatsAccumulator accumulator) {
        if (array.isEmpty()) {
            return true;
        }
        for (var element : array) {
            if (!element.isObject()) {
                return false;
            }
            var source = element.get("source");
            var target = element.get("target");
            if (!scanDiffSide(source, matcher, accumulator)
                || !scanDiffSide(target, matcher, accumulator)) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanDiffSide(JsonNode side, UrlMatcher matcher,
        MatchStatsAccumulator accumulator) {
        if (side == null || side.isNull()) {
            return true;
        }
        if (!side.isObject()) {
            return false;
        }
        var lines = side.get("lines");
        if (lines == null || lines.isNull()) {
            return true;
        }
        if (!lines.isArray()) {
            return false;
        }
        for (var line : lines) {
            if (!line.isTextual()) {
                return false;
            }
            accumulator.add(matcher.count(line.asText()));
        }
        return true;
    }

    private static boolean looksLikeJsonContainer(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (!Character.isWhitespace(ch)) {
                return ch == '{' || ch == '[';
            }
        }
        return false;
    }

    private static JsonNode tryParse(String value) {
        try {
            return HaloJson.readTree(value);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static String annotation(Map<String, Object> data, String key) {
        var metadata = data.get("metadata");
        if (!(metadata instanceof Map<?, ?> metadataMap)) {
            return null;
        }
        var annotations = metadataMap.get("annotations");
        if (!(annotations instanceof Map<?, ?> annotationMap)) {
            return null;
        }
        var value = annotationMap.get(key);
        return value instanceof String string ? string : null;
    }

    private static String firstNonBlankString(Map<String, Object> data, List<List<String>> paths) {
        if (data == null) {
            return null;
        }
        for (var path : paths) {
            Object current = data;
            for (var segment : path) {
                if (!(current instanceof Map<?, ?> map)) {
                    current = null;
                    break;
                }
                current = map.get(segment);
            }
            if (current instanceof String string && Texts.isNotBlank(string)) {
                return string;
            }
        }
        return null;
    }

    private static String escapePointerToken(String token) {
        return token.replace("~", "~0").replace("/", "~1");
    }

    private static final class MatchStatsAccumulator {
        private int replacements;
        private final Set<String> attachmentNames = new LinkedHashSet<>();

        private void add(MatchStats stats) {
            if (stats == null || !stats.matched()) {
                return;
            }
            replacements += stats.replacements();
            attachmentNames.addAll(stats.byAttachment().keySet());
        }
    }
}
