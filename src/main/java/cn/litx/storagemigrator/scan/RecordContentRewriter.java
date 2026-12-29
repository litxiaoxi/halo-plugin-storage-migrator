package cn.litx.storagemigrator.scan;

import cn.litx.storagemigrator.match.AttachmentRenames;
import cn.litx.storagemigrator.match.MatchStats;
import cn.litx.storagemigrator.match.UrlReplacer;
import cn.litx.storagemigrator.support.AvatarReferences;
import cn.litx.storagemigrator.support.Digests;
import cn.litx.storagemigrator.support.HaloJson;
import cn.litx.storagemigrator.support.Texts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Structured field rewriter mirroring {@link RecordContentScanner}: walks all
 * rewriteable string values of an extension record and replaces old URLs in
 * place, keeping identity/concurrency fields and object keys untouched.
 *
 * <p>Special structures: Snapshot {@code spec.rawPatch}/{@code spec.contentPatch}
 * (base full content or line-level diff arrays rewritten structurally so field
 * order and {@code position/changePosition/type} are preserved) and nested JSON
 * strings re-serialized as valid escaped JSON.
 */
public final class RecordContentRewriter {

    private static final int MAX_JSON_DEPTH = 8;

    private static final Set<String> SKIPPED_ROOT_KEYS = Set.of("apiVersion", "kind");

    private static final Set<String> SKIPPED_METADATA_KEYS = Set.of(
        "name", "generateName", "creationTimestamp", "deletionTimestamp",
        "version", "finalizers", "ownerReferences");

    private static final Set<String> SNAPSHOT_PATCH_FIELDS = Set.of("rawPatch", "contentPatch");

    private static final String KEEP_RAW_ANNOTATION = "content.halo.run/keep-raw";

    private RecordContentRewriter() {
    }

    /** Result of looking up a JSON Pointer path inside record data. */
    public record FieldLookup(boolean present, boolean string, String value) {

        public static FieldLookup missing() {
            return new FieldLookup(false, false, null);
        }

        public static FieldLookup nonString() {
            return new FieldLookup(true, false, null);
        }

        public static FieldLookup ofString(String value) {
            return new FieldLookup(true, true, value == null ? "" : value);
        }
    }

    /**
     * Rewrites a deep copy of the record data. The input map is never
     * mutated; hit fields carry before/after digests.
     */
    public static RewrittenRecord rewrite(Map<String, Object> data, UrlReplacer replacer) {
        if (data == null || replacer == null || replacer.isEmpty()) {
            return new RewrittenRecord(data, List.of(), 0);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> copy = (Map<String, Object>) deepCopy(data);
        var fields = new ArrayList<FieldRewrite>();
        boolean snapshot = RecordContentScanner.isSnapshot(copy);
        boolean keepRaw = snapshot && "true".equalsIgnoreCase(annotation(copy, KEEP_RAW_ANNOTATION));
        boolean user = AvatarReferences.isUserRecord(copy);
        walkMap(copy, "", fields, replacer, snapshot, keepRaw, false, user,
            replacer.attachmentRenames());
        int total = fields.stream().mapToInt(FieldRewrite::replacements).sum();
        return new RewrittenRecord(copy, fields, total);
    }

    /**
     * Result of rewriting only selected JSON Pointer paths of a record copy.
     */
    public record PathRewriteResult(Map<String, Object> data, int replacements) {

        public boolean changed() {
            return replacements > 0;
        }
    }

    /**
     * Rewrites only the string fields addressed by the given JSON Pointers on
     * a deep copy of the record data. Missing or non-string paths are left
     * untouched. Used by rollback to restore just the affected fields without
     * touching any other content.
     */
    public static PathRewriteResult rewritePaths(Map<String, Object> data,
        Collection<String> pointers, UrlReplacer replacer) {
        if (data == null) {
            return new PathRewriteResult(null, 0);
        }
        if (pointers == null || pointers.isEmpty() || replacer == null || replacer.isEmpty()) {
            return new PathRewriteResult(data, 0);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> copy = (Map<String, Object>) deepCopy(data);
        boolean snapshot = RecordContentScanner.isSnapshot(copy);
        boolean keepRaw = snapshot && "true".equalsIgnoreCase(annotation(copy, KEEP_RAW_ANNOTATION));
        boolean user = AvatarReferences.isUserRecord(copy);
        int total = 0;
        for (var pointer : pointers) {
            total += rewritePointer(copy, pointer, snapshot, keepRaw, user, replacer);
        }
        return new PathRewriteResult(copy, total);
    }

    private static int rewritePointer(Map<String, Object> data, String pointer, boolean snapshot,
        boolean keepRaw, boolean user, UrlReplacer replacer) {
        if (Texts.isBlank(pointer) || !pointer.startsWith("/")) {
            return 0;
        }
        Object current = data;
        int index = 1;
        while (true) {
            int slash = pointer.indexOf('/', index);
            String rawToken = slash < 0
                ? pointer.substring(index) : pointer.substring(index, slash);
            String token = rawToken.replace("~1", "/").replace("~0", "~");
            boolean last = slash < 0;
            if (last) {
                if (current instanceof Map<?, ?> map && map.containsKey(token)
                    && map.get(token) instanceof String string) {
                    var outcome = rewritePointerValue(pointer, string, snapshot, keepRaw, user,
                        replacer);
                    if (outcome.changed()) {
                        @SuppressWarnings("unchecked")
                        var mutable = (Map<Object, Object>) map;
                        mutable.put(token, outcome.value());
                    }
                    return outcome.replacements();
                }
                if (current instanceof List<?> list) {
                    int arrayIndex;
                    try {
                        arrayIndex = Integer.parseInt(token);
                    } catch (NumberFormatException error) {
                        return 0;
                    }
                    if (arrayIndex < 0 || arrayIndex >= list.size()
                        || !(list.get(arrayIndex) instanceof String string)) {
                        return 0;
                    }
                    var outcome = rewritePointerValue(pointer, string, snapshot, keepRaw, user,
                        replacer);
                    if (outcome.changed()) {
                        @SuppressWarnings("unchecked")
                        var mutable = (List<Object>) list;
                        mutable.set(arrayIndex, outcome.value());
                    }
                    return outcome.replacements();
                }
                return 0;
            }
            if (current instanceof Map<?, ?> map) {
                if (!map.containsKey(token)) {
                    return 0;
                }
                current = map.get(token);
            } else if (current instanceof List<?> list) {
                int arrayIndex;
                try {
                    arrayIndex = Integer.parseInt(token);
                } catch (NumberFormatException error) {
                    return 0;
                }
                if (arrayIndex < 0 || arrayIndex >= list.size()) {
                    return 0;
                }
                current = list.get(arrayIndex);
            } else {
                return 0;
            }
            index = slash + 1;
        }
    }

    private static TextOutcome rewritePointerValue(String pointer, String value, boolean snapshot,
        boolean keepRaw, boolean user, UrlReplacer replacer) {
        if (user && AvatarReferences.isAvatarAnnotationPointer(pointer)) {
            var renamed = AttachmentRenames.renamed(replacer.attachmentRenames(), value);
            return renamed == null
                ? TextOutcome.unchanged(value)
                : new TextOutcome(renamed, 1, List.of(value));
        }
        if (snapshot && (pointer.equals("/spec/rawPatch")
            || pointer.equals("/spec/contentPatch"))) {
            return rewriteSnapshotPatch(value, keepRaw, replacer);
        }
        return rewriteStringValue(value, replacer, 0);
    }

    /**
     * Reads a string field by JSON Pointer path. Arrays are addressed by
     * decimal index tokens (e.g. {@code /spec/htmlMetas/0/name}).
     */
    public static FieldLookup lookup(Map<String, Object> data, String pointer) {
        if (data == null || Texts.isBlank(pointer) || !pointer.startsWith("/")) {
            return FieldLookup.missing();
        }
        Object current = data;
        int index = 1;
        while (true) {
            int slash = pointer.indexOf('/', index);
            String rawToken = slash < 0
                ? pointer.substring(index) : pointer.substring(index, slash);
            String token = rawToken.replace("~1", "/").replace("~0", "~");
            if (current instanceof Map<?, ?> map) {
                if (!map.containsKey(token)) {
                    return FieldLookup.missing();
                }
                current = map.get(token);
            } else if (current instanceof List<?> list) {
                int arrayIndex;
                try {
                    arrayIndex = Integer.parseInt(token);
                } catch (NumberFormatException error) {
                    return FieldLookup.missing();
                }
                if (arrayIndex < 0 || arrayIndex >= list.size()) {
                    return FieldLookup.missing();
                }
                current = list.get(arrayIndex);
            } else {
                return FieldLookup.missing();
            }
            if (slash < 0) {
                break;
            }
            index = slash + 1;
        }
        if (current == null) {
            return FieldLookup.nonString();
        }
        if (current instanceof String string) {
            return FieldLookup.ofString(string);
        }
        return FieldLookup.nonString();
    }

    private static void walkMap(Map<?, ?> map, String path, List<FieldRewrite> fields,
        UrlReplacer replacer, boolean snapshot, boolean keepRaw, boolean inMetadata,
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
                walkMap(childMap, childPath, fields, replacer, snapshot, keepRaw, childInMetadata,
                    user, attachmentRenames);
            } else if (value instanceof List<?> list) {
                walkList(list, childPath, fields, replacer, snapshot, keepRaw);
            } else if (value instanceof String string) {
                if (user && "/metadata/annotations".equals(path)
                    && AvatarReferences.isAvatarAnnotation(key)) {
                    var renamed = AttachmentRenames.renamed(attachmentRenames, string);
                    if (renamed != null) {
                        @SuppressWarnings("unchecked")
                        var mutable = (Map<Object, Object>) map;
                        mutable.put(key, renamed);
                        fields.add(new FieldRewrite(childPath, 1, List.of(string),
                            Digests.sha256Hex(string), Digests.sha256Hex(renamed)));
                    }
                    continue;
                }
                TextOutcome outcome;
                if (snapshot && path.equals("/spec") && SNAPSHOT_PATCH_FIELDS.contains(key)) {
                    outcome = rewriteSnapshotPatch(string, keepRaw, replacer);
                } else {
                    outcome = rewriteStringValue(string, replacer, 0);
                }
                if (outcome.changed()) {
                    @SuppressWarnings("unchecked")
                    var mutable = (Map<Object, Object>) map;
                    mutable.put(key, outcome.value());
                    fields.add(new FieldRewrite(childPath, outcome.replacements(),
                        outcome.attachmentNames(), Digests.sha256Hex(string),
                        Digests.sha256Hex(outcome.value())));
                }
            }
        }
    }

    private static void walkList(List<?> list, String path, List<FieldRewrite> fields,
        UrlReplacer replacer, boolean snapshot, boolean keepRaw) {
        for (int i = 0; i < list.size(); i++) {
            var childPath = path + "/" + i;
            var value = list.get(i);
            if (value instanceof Map<?, ?> childMap) {
                walkMap(childMap, childPath, fields, replacer, snapshot, keepRaw, false, false,
                    Map.of());
            } else if (value instanceof List<?> childList) {
                walkList(childList, childPath, fields, replacer, snapshot, keepRaw);
            } else if (value instanceof String string) {
                var outcome = rewriteStringValue(string, replacer, 0);
                if (outcome.changed()) {
                    @SuppressWarnings("unchecked")
                    var mutable = (List<Object>) list;
                    mutable.set(i, outcome.value());
                    fields.add(new FieldRewrite(childPath, outcome.replacements(),
                        outcome.attachmentNames(), Digests.sha256Hex(string),
                        Digests.sha256Hex(outcome.value())));
                }
            }
        }
    }

    private static TextOutcome rewriteStringValue(String value, UrlReplacer replacer, int depth) {
        if (Texts.isBlank(value)) {
            return TextOutcome.unchanged(value);
        }
        if (depth < MAX_JSON_DEPTH && looksLikeJsonContainer(value)) {
            var node = tryParse(value);
            if (node != null && (node.isObject() || node.isArray())) {
                var accumulator = new Accumulator();
                var rewrittenNode = rewriteJsonNode(node, replacer, depth + 1, accumulator);
                if (accumulator.replacements > 0) {
                    var serialized = writeNode(rewrittenNode);
                    return new TextOutcome(serialized, accumulator.replacements,
                        new ArrayList<>(accumulator.attachmentNames));
                }
                return TextOutcome.unchanged(value);
            }
        }
        var result = replacer.replace(value);
        if (result.stats().matched()) {
            return new TextOutcome(result.text(), result.stats().replacements(),
                new ArrayList<>(result.stats().byAttachment().keySet()));
        }
        return TextOutcome.unchanged(value);
    }

    private static JsonNode rewriteJsonNode(JsonNode node, UrlReplacer replacer, int depth,
        Accumulator accumulator) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isTextual()) {
            var text = node.asText();
            if (depth < MAX_JSON_DEPTH && looksLikeJsonContainer(text)) {
                var nested = tryParse(text);
                if (nested != null && (nested.isObject() || nested.isArray())) {
                    int before = accumulator.replacements;
                    var rewritten = rewriteJsonNode(nested, replacer, depth + 1, accumulator);
                    if (accumulator.replacements > before) {
                        return TextNode.valueOf(writeNode(rewritten));
                    }
                    return node;
                }
            }
            var result = replacer.replace(text);
            if (result.stats().matched()) {
                accumulator.add(result.stats());
                return TextNode.valueOf(result.text());
            }
            return node;
        }
        if (node.isObject()) {
            var object = (ObjectNode) node;
            var names = new ArrayList<String>();
            var fields = object.fields();
            while (fields.hasNext()) {
                names.add(fields.next().getKey());
            }
            for (var name : names) {
                var child = object.get(name);
                var rewritten = rewriteJsonNode(child, replacer, depth, accumulator);
                if (rewritten != child) {
                    object.set(name, rewritten);
                }
            }
            return object;
        }
        if (node.isArray()) {
            var array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                var child = array.get(i);
                var rewritten = rewriteJsonNode(child, replacer, depth, accumulator);
                if (rewritten != child) {
                    array.set(i, rewritten);
                }
            }
            return array;
        }
        return node;
    }

    private static TextOutcome rewriteSnapshotPatch(String value, boolean keepRaw,
        UrlReplacer replacer) {
        if (Texts.isBlank(value)) {
            return TextOutcome.unchanged(value);
        }
        if (!keepRaw) {
            var node = tryParse(value);
            if (node != null && node.isArray() && isDiffArray(node)) {
                var accumulator = new Accumulator();
                rewriteDiffArray((ArrayNode) node, replacer, accumulator);
                if (accumulator.replacements > 0) {
                    var serialized = writeNode(node);
                    return new TextOutcome(serialized, accumulator.replacements,
                        new ArrayList<>(accumulator.attachmentNames));
                }
                return TextOutcome.unchanged(value);
            }
        }
        var result = replacer.replace(value);
        if (result.stats().matched()) {
            return new TextOutcome(result.text(), result.stats().replacements(),
                new ArrayList<>(result.stats().byAttachment().keySet()));
        }
        return TextOutcome.unchanged(value);
    }

    private static boolean isDiffArray(JsonNode array) {
        if (array.isEmpty()) {
            return true;
        }
        for (var element : array) {
            if (!element.isObject()) {
                return false;
            }
            if (!isDiffSide(element.get("source")) || !isDiffSide(element.get("target"))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDiffSide(JsonNode side) {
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
        }
        return true;
    }

    private static void rewriteDiffArray(ArrayNode array, UrlReplacer replacer,
        Accumulator accumulator) {
        for (var element : array) {
            rewriteDiffSide(element.get("source"), replacer, accumulator);
            rewriteDiffSide(element.get("target"), replacer, accumulator);
        }
    }

    private static void rewriteDiffSide(JsonNode side, UrlReplacer replacer,
        Accumulator accumulator) {
        if (side == null || side.isNull()) {
            return;
        }
        var lines = side.get("lines");
        if (lines == null || !lines.isArray()) {
            return;
        }
        var array = (ArrayNode) lines;
        for (int i = 0; i < array.size(); i++) {
            var line = array.get(i);
            if (!line.isTextual()) {
                continue;
            }
            var result = replacer.replace(line.asText());
            if (result.stats().matched()) {
                array.set(i, TextNode.valueOf(result.text()));
                accumulator.add(result.stats());
            }
        }
    }

    private static String writeNode(JsonNode node) {
        try {
            return HaloJson.mapper().writeValueAsString(node);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalArgumentException("Unable to serialize JSON", error);
        }
    }

    private static Object deepCopy(Object value) {
        if (value instanceof Map<?, ?> map) {
            var copy = new LinkedHashMap<Object, Object>();
            for (var entry : map.entrySet()) {
                copy.put(entry.getKey(), deepCopy(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            var copy = new ArrayList<Object>(list.size());
            for (var element : list) {
                copy.add(deepCopy(element));
            }
            return copy;
        }
        return value;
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

    private static String escapePointerToken(String token) {
        return token.replace("~", "~0").replace("/", "~1");
    }

    private record TextOutcome(String value, int replacements, List<String> attachmentNames) {

        private static TextOutcome unchanged(String value) {
            return new TextOutcome(value, 0, List.of());
        }

        private boolean changed() {
            return replacements > 0;
        }
    }

    private static final class Accumulator {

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
