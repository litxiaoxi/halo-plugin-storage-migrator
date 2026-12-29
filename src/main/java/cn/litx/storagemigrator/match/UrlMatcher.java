package cn.litx.storagemigrator.match;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Single-pass, literal, longest-first URL matcher. Patterns are stored in a
 * character trie; at each start position the longest matching pattern with
 * valid boundaries is chosen and scanning resumes after it. No regular
 * expressions are involved.
 */
public final class UrlMatcher {

    private static final UrlMatcher EMPTY = new UrlMatcher(Map.of(), Map.of());

    /** Characters that may not appear immediately before or after a match. */
    private static final String BOUNDARY_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        + "abcdefghijklmnopqrstuvwxyz0123456789._~%/-";

    private final Map<String, PatternGroup> patterns;
    private final Map<String, String> attachmentRenames;
    private final Node root;

    private UrlMatcher(Map<String, PatternGroup> patterns, Map<String, String> attachmentRenames) {
        this.patterns = patterns;
        this.attachmentRenames = attachmentRenames;
        this.root = buildTrie(patterns);
    }

    public static UrlMatcher empty() {
        return EMPTY;
    }

    public static UrlMatcher of(List<UrlPattern> patterns) {
        return of(patterns, Map.of());
    }

    public static UrlMatcher of(List<UrlPattern> patterns, Map<String, String> attachmentRenames) {
        var renames = AttachmentRenames.normalize(attachmentRenames);
        var grouped = new LinkedHashMap<String, PatternGroup>();
        if (patterns != null) {
            for (var pattern : patterns) {
                if (pattern == null || pattern.pattern() == null || pattern.pattern().isEmpty()) {
                    continue;
                }
                var group = grouped.computeIfAbsent(pattern.pattern(),
                    key -> new PatternGroup(pattern.pattern(), pattern.canonicalUrl(),
                        pattern.encoding(), new LinkedHashSet<>()));
                group.attachmentNames().add(pattern.attachmentName());
            }
        }
        if (grouped.isEmpty() && renames.isEmpty()) {
            return EMPTY;
        }
        return new UrlMatcher(Collections.unmodifiableMap(grouped), renames);
    }

    public boolean isEmpty() {
        return patterns.isEmpty() && attachmentRenames.isEmpty();
    }

    /** Old-attachment-name to new-attachment-name renames; never null. */
    public Map<String, String> attachmentRenames() {
        return attachmentRenames;
    }

    public int patternCount() {
        return patterns.size();
    }

    /** Counts all non-overlapping matches and attributes them per attachment. */
    public MatchStats count(String text) {
        if (text == null || text.isEmpty() || root.children.isEmpty()) {
            return MatchStats.EMPTY;
        }
        int replacements = 0;
        Map<String, Integer> byAttachment = null;
        int index = 0;
        int length = text.length();
        while (index < length) {
            var candidates = collectCandidates(text, index);
            if (candidates.isEmpty()) {
                index++;
                continue;
            }
            Match candidate = null;
            for (var option : candidates) {
                if (boundariesValid(text, option.start, option.end)) {
                    candidate = option;
                    break;
                }
            }
            if (candidate == null) {
                index++;
                continue;
            }
            replacements++;
            if (byAttachment == null) {
                byAttachment = new LinkedHashMap<>();
            }
            for (var attachmentName : candidate.attachmentNames) {
                if (attachmentName != null) {
                    byAttachment.merge(attachmentName, 1, Integer::sum);
                }
            }
            index = candidate.end;
        }
        return replacements == 0
            ? MatchStats.EMPTY : new MatchStats(replacements, byAttachment);
    }

    /** Existence-only check used for zero-reference scans. */
    public boolean matches(String text) {
        if (text == null || text.isEmpty() || root.children.isEmpty()) {
            return false;
        }
        int index = 0;
        int length = text.length();
        while (index < length) {
            var candidates = collectCandidates(text, index);
            for (var option : candidates) {
                if (boundariesValid(text, option.start, option.end)) {
                    return true;
                }
            }
            index++;
        }
        return false;
    }

    /**
     * Finds terminal candidates starting at {@code start}, ordered by length
     * descending (longest first).
     */
    private List<Match> collectCandidates(String text, int start) {
        Node node = root;
        List<Match> candidates = null;
        int index = start;
        int length = text.length();
        while (index < length) {
            var child = node.children.get(text.charAt(index));
            if (child == null) {
                break;
            }
            index++;
            if (!child.groups.isEmpty()) {
                if (candidates == null) {
                    candidates = new ArrayList<>();
                }
                for (var group : child.groups) {
                    candidates.add(new Match(start, index, group.attachmentNames()));
                }
            }
            node = child;
        }
        if (candidates == null) {
            return List.of();
        }
        candidates.sort(Comparator.comparingInt((Match match) -> match.end - match.start).reversed());
        return candidates;
    }

    private static boolean boundariesValid(String text, int start, int end) {
        if (start > 0 && isBoundaryChar(text.charAt(start - 1))) {
            return false;
        }
        return end >= text.length() || !isBoundaryChar(text.charAt(end));
    }

    private static boolean isBoundaryChar(char ch) {
        return ch < 128 && BOUNDARY_CHARS.indexOf(ch) >= 0;
    }

    private static Node buildTrie(Map<String, PatternGroup> patterns) {
        var root = new Node();
        for (var group : patterns.values()) {
            Node node = root;
            var pattern = group.pattern();
            for (int i = 0; i < pattern.length(); i++) {
                node = node.children.computeIfAbsent(pattern.charAt(i), ignored -> new Node());
            }
            node.groups.add(group);
        }
        return root;
    }

    private record PatternGroup(String pattern, String canonicalUrl, UrlEncoding encoding,
        Set<String> attachmentNames) {
    }

    private record Match(int start, int end, Set<String> attachmentNames) {
    }

    private static final class Node {
        private final Map<Character, Node> children = new LinkedHashMap<>();
        private final List<PatternGroup> groups = new ArrayList<>();
    }
}
