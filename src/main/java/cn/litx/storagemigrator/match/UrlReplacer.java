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
 * Single-pass, longest-first literal URL replacer extending the P2 matching
 * core. Every old URL is expanded into its surface forms (raw, relative,
 * single-layer percent encoding, HTML entities, JSON-escaped slashes) and a
 * match writes the new URL back in the same encoding form. Extra query/fragment
 * suffixes following a matched URL are merged structurally without producing
 * double {@code ?} or {@code #}. Replacements are never chained: scanning
 * resumes after the matched surface, so an already written new URL is not
 * matched again even if it contains another old URL.
 */
public final class UrlReplacer {

    private static final UrlReplacer EMPTY = new UrlReplacer(List.of(), Map.of());

    /** Characters that may not appear immediately before or after a match. */
    private static final String BOUNDARY_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        + "abcdefghijklmnopqrstuvwxyz0123456789._~%/-";

    private static final String QUERY_TERMINATORS = " \t\r\n\"'<>()[],";

    private final Node root;
    private final Map<String, String> attachmentRenames;

    private UrlReplacer(List<Terminal> terminals, Map<String, String> attachmentRenames) {
        this.root = new Node();
        this.attachmentRenames = attachmentRenames;
        for (var terminal : terminals) {
            Node node = root;
            var surface = terminal.surface();
            for (int i = 0; i < surface.length(); i++) {
                node = node.children.computeIfAbsent(surface.charAt(i), ignored -> new Node());
            }
            node.terminals.add(terminal);
        }
    }

    public static UrlReplacer empty() {
        return EMPTY;
    }

    public static UrlReplacer of(UrlPatternBuilder patternBuilder,
        List<UrlReplacement> replacements) {
        return of(patternBuilder, replacements, Map.of());
    }

    public static UrlReplacer of(UrlPatternBuilder patternBuilder,
        List<UrlReplacement> replacements, Map<String, String> attachmentRenames) {
        var renames = AttachmentRenames.normalize(attachmentRenames);
        var grouped = new LinkedHashMap<String, TerminalDraft>();
        if (patternBuilder != null && replacements != null) {
            for (var replacement : replacements) {
                if (replacement == null || replacement.oldUrl() == null
                    || replacement.oldUrl().isBlank() || replacement.newUrl() == null
                    || replacement.newUrl().isBlank()
                    || replacement.newUrl().equals(replacement.oldUrl())) {
                    continue;
                }
                for (var form : patternBuilder.surfaceForms(replacement.oldUrl())) {
                    if (form.surface() == null || form.surface().isEmpty()) {
                        continue;
                    }
                    var existing = grouped.get(form.surface());
                    if (existing == null) {
                        grouped.put(form.surface(), new TerminalDraft(form.surface(),
                            replacement.newUrl(), form.encoding(), replacement.attachmentName()));
                    } else if (existing.newUrl.equals(replacement.newUrl())) {
                        if (replacement.attachmentName() != null) {
                            existing.attachmentNames.add(replacement.attachmentName());
                        }
                    }
                    // A different new URL for the same surface is a mapping conflict
                    // rejected before rewriting; the first rule wins defensively.
                }
            }
        }
        if (grouped.isEmpty() && renames.isEmpty()) {
            return EMPTY;
        }
        var terminals = new ArrayList<Terminal>(grouped.size());
        for (var draft : grouped.values()) {
            terminals.add(new Terminal(draft.surface, draft.newUrl, draft.encoding,
                Collections.unmodifiableSet(draft.attachmentNames)));
        }
        return new UrlReplacer(terminals, renames);
    }

    public boolean isEmpty() {
        return root.children.isEmpty() && attachmentRenames.isEmpty();
    }

    /** Old-attachment-name to new-attachment-name renames; never null. */
    public Map<String, String> attachmentRenames() {
        return attachmentRenames;
    }

    /** Replaces all matches in the text. */
    public Result replace(String text) {
        if (text == null || text.isEmpty() || root.children.isEmpty()) {
            return new Result(text, MatchStats.EMPTY);
        }
        StringBuilder out = null;
        int copied = 0;
        int index = 0;
        int length = text.length();
        int replacements = 0;
        Map<String, Integer> byAttachment = null;
        while (index < length) {
            var candidates = collectCandidates(text, index);
            Terminal chosen = null;
            int matchEnd = -1;
            for (var candidate : candidates) {
                if (boundariesValid(text, candidate.start, candidate.end)) {
                    chosen = candidate.terminal;
                    matchEnd = candidate.end;
                    break;
                }
            }
            if (chosen == null) {
                index++;
                continue;
            }
            if (out == null) {
                out = new StringBuilder(length + 64);
            }
            out.append(text, copied, index);
            var rendered = render(chosen, text, matchEnd);
            out.append(rendered.text());
            copied = rendered.nextIndex();
            index = rendered.nextIndex();
            replacements++;
            if (byAttachment == null) {
                byAttachment = new LinkedHashMap<>();
            }
            for (var attachmentName : chosen.attachmentNames) {
                if (attachmentName != null) {
                    byAttachment.merge(attachmentName, 1, Integer::sum);
                }
            }
        }
        if (replacements == 0) {
            return new Result(text, MatchStats.EMPTY);
        }
        out.append(text, copied, length);
        return new Result(out.toString(), new MatchStats(replacements, byAttachment));
    }

    /**
     * Renders the new URL in the matched encoding form, merging an adjacent
     * query/fragment suffix when needed.
     */
    private static Rendered render(Terminal terminal, String text, int matchEnd) {
        var newUrl = terminal.newUrl;
        boolean hasQuery = newUrl.indexOf('?') >= 0;
        boolean hasFragment = newUrl.indexOf('#') >= 0;
        if (!hasQuery && !hasFragment) {
            return new Rendered(encode(newUrl, terminal.encoding), matchEnd);
        }
        int length = text.length();
        char next = matchEnd < length ? text.charAt(matchEnd) : '\0';
        if (!hasFragment) {
            if (next == '?') {
                return new Rendered(encode(newUrl + '&', terminal.encoding), matchEnd + 1);
            }
            return new Rendered(encode(newUrl, terminal.encoding), matchEnd);
        }
        // The new URL carries a fragment: keep at most one '#' in the result.
        var parts = splitUrl(newUrl);
        if (next == '#') {
            // The suffix fragment wins; drop the new URL's own fragment.
            var withoutFragment = parts.query == null
                ? parts.base : parts.base + "?" + parts.query;
            return new Rendered(encode(withoutFragment, terminal.encoding), matchEnd);
        }
        if (next == '?') {
            int queryEnd = matchEnd + 1;
            while (queryEnd < length) {
                char ch = text.charAt(queryEnd);
                if (ch == '#' || isQueryTerminator(ch)) {
                    break;
                }
                queryEnd++;
            }
            var suffixQuery = text.substring(matchEnd + 1, queryEnd);
            var mergedQuery = parts.query == null
                ? suffixQuery : parts.query + "&" + suffixQuery;
            boolean suffixHasFragment = queryEnd < length && text.charAt(queryEnd) == '#';
            var rendered = parts.base + "?" + mergedQuery
                + (suffixHasFragment ? "" : "#" + parts.fragment);
            return new Rendered(encode(rendered, terminal.encoding), queryEnd);
        }
        return new Rendered(encode(newUrl, terminal.encoding), matchEnd);
    }

    private static UrlParts splitUrl(String url) {
        int hash = url.indexOf('#');
        String fragment = hash >= 0 ? url.substring(hash + 1) : null;
        String beforeFragment = hash >= 0 ? url.substring(0, hash) : url;
        int question = beforeFragment.indexOf('?');
        String query = question >= 0 ? beforeFragment.substring(question + 1) : null;
        String base = question >= 0 ? beforeFragment.substring(0, question) : beforeFragment;
        return new UrlParts(base, query, fragment);
    }

    private static boolean isQueryTerminator(char ch) {
        return ch < 128 && QUERY_TERMINATORS.indexOf(ch) >= 0;
    }

    /** Writes the URL in the same encoding form as the matched surface. */
    public static String encode(String url, UrlEncoding encoding) {
        if (url == null || encoding == null) {
            return url;
        }
        return switch (encoding) {
            case RAW -> url;
            case PERCENT_ENCODED -> UrlPatternBuilder.percentEncode(url);
            case HTML_ESCAPE -> UrlPatternBuilder.htmlEscape(url);
            case HTML_SLASH_ENTITY_HEX -> url.replace("/", "&#x2F;");
            case HTML_SLASH_ENTITY_DEC -> url.replace("/", "&#47;");
            case JSON_ESCAPED -> url.replace("/", "\\/");
        };
    }

    /** Finds terminal candidates starting at {@code start}, longest first. */
    private List<Candidate> collectCandidates(String text, int start) {
        Node node = root;
        List<Candidate> candidates = null;
        int index = start;
        int length = text.length();
        while (index < length) {
            var child = node.children.get(text.charAt(index));
            if (child == null) {
                break;
            }
            index++;
            if (!child.terminals.isEmpty()) {
                if (candidates == null) {
                    candidates = new ArrayList<>();
                }
                for (var terminal : child.terminals) {
                    candidates.add(new Candidate(start, index, terminal));
                }
            }
            node = child;
        }
        if (candidates == null) {
            return List.of();
        }
        candidates.sort(Comparator.comparingInt((Candidate candidate) -> candidate.end - candidate.start)
            .reversed());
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

    /** Result of replacing a text: the rewritten text and match statistics. */
    public record Result(String text, MatchStats stats) {
    }

    private record Rendered(String text, int nextIndex) {
    }

    private record UrlParts(String base, String query, String fragment) {
    }

    private record Candidate(int start, int end, Terminal terminal) {
    }

    private record Terminal(String surface, String newUrl, UrlEncoding encoding,
        Set<String> attachmentNames) {
    }

    private static final class TerminalDraft {

        private final String surface;
        private final String newUrl;
        private final UrlEncoding encoding;
        private final Set<String> attachmentNames = new LinkedHashSet<>();

        private TerminalDraft(String surface, String newUrl, UrlEncoding encoding,
            String attachmentName) {
            this.surface = surface;
            this.newUrl = newUrl;
            this.encoding = encoding;
            if (attachmentName != null) {
                attachmentNames.add(attachmentName);
            }
        }
    }

    private static final class Node {

        private final Map<Character, Node> children = new LinkedHashMap<>();
        private final List<Terminal> terminals = new ArrayList<>();
    }
}
