package cn.litx.storagemigrator.match;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Count of URL matches in a text, total and per old attachment.
 */
public record MatchStats(int replacements, Map<String, Integer> byAttachment) {

    public static final MatchStats EMPTY = new MatchStats(0, Map.of());

    public MatchStats {
        byAttachment = byAttachment == null
            ? Map.of()
            : Collections.unmodifiableMap(new LinkedHashMap<>(byAttachment));
    }

    public boolean matched() {
        return replacements > 0;
    }

    public MatchStats plus(MatchStats other) {
        if (other == null || !other.matched()) {
            return this;
        }
        if (!matched()) {
            return other;
        }
        var merged = new LinkedHashMap<String, Integer>(byAttachment);
        other.byAttachment.forEach((name, count) -> merged.merge(name, count, Integer::sum));
        return new MatchStats(replacements + other.replacements, merged);
    }
}
