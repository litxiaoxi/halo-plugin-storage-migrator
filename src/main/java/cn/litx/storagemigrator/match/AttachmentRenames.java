package cn.litx.storagemigrator.match;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Old-attachment-name to new-attachment-name renames applied to records that
 * reference attachments by name instead of by URL (for example Halo's User
 * avatar annotations).
 */
public final class AttachmentRenames {

    public static final Map<String, String> EMPTY = Map.of();

    private AttachmentRenames() {
    }

    /** Drops blank or no-op entries and returns an immutable ordered copy. */
    public static Map<String, String> normalize(Map<String, String> renames) {
        if (renames == null || renames.isEmpty()) {
            return EMPTY;
        }
        var normalized = new LinkedHashMap<String, String>();
        for (var entry : renames.entrySet()) {
            var from = entry.getKey();
            var to = entry.getValue();
            if (from == null || from.isBlank() || to == null || to.isBlank()
                || from.equals(to)) {
                continue;
            }
            normalized.putIfAbsent(from, to);
        }
        return normalized.isEmpty()
            ? EMPTY : Collections.unmodifiableMap(normalized);
    }

    /** Returns the renamed attachment name, or {@code null} when unchanged. */
    public static String renamed(Map<String, String> renames, String name) {
        if (renames == null || renames.isEmpty() || name == null) {
            return null;
        }
        var renamed = renames.get(name);
        return renamed == null || renamed.equals(name) ? null : renamed;
    }
}
