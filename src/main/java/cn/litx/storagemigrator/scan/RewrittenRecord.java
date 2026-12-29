package cn.litx.storagemigrator.scan;

import java.util.List;
import java.util.Map;

/**
 * Outcome of rewriting one extension record in memory: a deep-copied data map
 * with only hit fields changed, plus the field intents.
 */
public record RewrittenRecord(Map<String, Object> data, List<FieldRewrite> fields,
    int totalReplacements) {

    public RewrittenRecord {
        fields = fields == null ? List.of() : List.copyOf(fields);
    }

    public boolean changed() {
        return totalReplacements > 0 && !fields.isEmpty();
    }
}
