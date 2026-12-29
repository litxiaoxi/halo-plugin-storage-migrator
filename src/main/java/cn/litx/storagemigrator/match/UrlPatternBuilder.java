package cn.litx.storagemigrator.match;

import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.UrlSupport;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Builds literal URL match patterns from old attachment URLs. Patterns are
 * plain literals (no dynamic regex); supported surface forms cover absolute
 * URLs, relative paths, single-layer percent encoding, HTML entities and
 * JSON-escaped slashes. Protocol is never normalized across schemes.
 */
public final class UrlPatternBuilder {

    private final Optional<URI> siteOrigin;

    public UrlPatternBuilder(Optional<URI> siteOrigin) {
        this.siteOrigin = siteOrigin == null ? Optional.empty() : siteOrigin;
    }

    /**
     * Builds patterns for all old attachments.
     *
     * @param attachmentUrls old attachment name to its URL list (permalink,
     *                       thumbnails and eligible historical aliases)
     */
    public List<UrlPattern> build(Map<String, ? extends Collection<String>> attachmentUrls) {
        if (attachmentUrls == null || attachmentUrls.isEmpty()) {
            return List.of();
        }
        var patterns = new LinkedHashMap<String, UrlPattern>();
        for (var entry : attachmentUrls.entrySet()) {
            var attachmentName = entry.getKey();
            if (Texts.isBlank(attachmentName) || entry.getValue() == null) {
                continue;
            }
            for (var raw : entry.getValue()) {
                for (var form : surfaceForms(raw)) {
                    var key = form.surface() + "\u0000" + attachmentName;
                    patterns.putIfAbsent(key, new UrlPattern(
                        form.surface(), form.canonicalUrl(), attachmentName, form.encoding()));
                }
            }
        }
        return new ArrayList<>(patterns.values());
    }

    /**
     * Normalizes a URL for conflict detection and matching: lowercase scheme
     * and host, default port omitted; relative paths are completed with the
     * site origin when configured.
     */
    public String canonicalize(String raw) {
        if (Texts.isBlank(raw)) {
            return null;
        }
        var trimmed = raw.strip();
        var parsed = UrlSupport.parse(trimmed);
        if (parsed.isEmpty()) {
            return trimmed;
        }
        var uri = parsed.get();
        if (uri.isAbsolute()) {
            if (!UrlSupport.isAbsoluteHttpUrl(uri)) {
                return trimmed;
            }
            return normalizedAbsolute(uri);
        }
        if (siteOrigin.isEmpty()) {
            return trimmed;
        }
        var origin = siteOrigin.get();
        try {
            var relative = new URI(trimmed);
            var resolved = origin.resolve(relative);
            if (UrlSupport.isAbsoluteHttpUrl(resolved)) {
                return normalizedAbsolute(resolved);
            }
        } catch (Exception ignored) {
            // Fall through to the raw string.
        }
        return trimmed;
    }

    /**
     * Returns all surface forms for one old URL, each tied to its canonical
     * URL.
     */
    public List<SurfaceForm> surfaceForms(String raw) {
        if (Texts.isBlank(raw)) {
            return List.of();
        }
        var canonical = canonicalize(raw);
        if (Texts.isBlank(canonical)) {
            return List.of();
        }
        var bases = new LinkedHashSet<String>();
        var trimmed = raw.strip();
        bases.add(canonical);
        bases.add(trimmed);
        var relative = relativeForm(canonical);
        if (relative != null) {
            bases.add(relative);
        }
        var forms = new LinkedHashMap<String, SurfaceForm>();
        for (var base : bases) {
            if (Texts.isBlank(base)) {
                continue;
            }
            addForm(forms, base, canonical, UrlEncoding.RAW);
            var percent = percentEncode(base);
            if (!percent.equals(base)) {
                addForm(forms, percent, canonical, UrlEncoding.PERCENT_ENCODED);
            }
            var html = htmlEscape(base);
            if (!html.equals(base)) {
                addForm(forms, html, canonical, UrlEncoding.HTML_ESCAPE);
            }
            if (base.indexOf('/') >= 0) {
                addForm(forms, base.replace("/", "&#x2F;"), canonical,
                    UrlEncoding.HTML_SLASH_ENTITY_HEX);
                addForm(forms, base.replace("/", "&#47;"), canonical,
                    UrlEncoding.HTML_SLASH_ENTITY_DEC);
                addForm(forms, base.replace("/", "\\/"), canonical,
                    UrlEncoding.JSON_ESCAPED);
            }
        }
        return new ArrayList<>(forms.values());
    }

    private void addForm(Map<String, SurfaceForm> forms, String surface, String canonical,
        UrlEncoding encoding) {
        if (Texts.isBlank(surface)) {
            return;
        }
        forms.putIfAbsent(surface, new SurfaceForm(surface, canonical, encoding));
    }

    /** Relative path+query form when the canonical URL belongs to the site origin. */
    private String relativeForm(String canonical) {
        if (siteOrigin.isEmpty()) {
            return null;
        }
        var parsed = UrlSupport.parse(canonical);
        if (parsed.isEmpty() || !UrlSupport.isAbsoluteHttpUrl(parsed.get())) {
            return null;
        }
        var uri = parsed.get();
        if (!UrlSupport.sameOrigin(siteOrigin.get(), uri)) {
            return null;
        }
        var path = uri.getRawPath();
        if (Texts.isBlank(path)) {
            return null;
        }
        var query = uri.getRawQuery();
        return query == null ? path : path + "?" + query;
    }

    private static String normalizedAbsolute(URI uri) {
        var scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        var host = uri.getHost().toLowerCase(Locale.ROOT);
        var port = UrlSupport.effectivePort(uri);
        boolean defaultPort = ("http".equals(scheme) && port == 80)
            || ("https".equals(scheme) && port == 443);
        var builder = new StringBuilder();
        builder.append(scheme).append("://").append(host);
        if (!defaultPort && port >= 0) {
            builder.append(':').append(port);
        }
        var path = uri.getRawPath();
        if (Texts.isNotBlank(path)) {
            builder.append(path);
        }
        if (uri.getRawQuery() != null) {
            builder.append('?').append(uri.getRawQuery());
        }
        if (uri.getRawFragment() != null) {
            builder.append('#').append(uri.getRawFragment());
        }
        return builder.toString();
    }

    /** RFC 3986 single-layer percent encoding (unreserved chars left as-is). */
    public static String percentEncode(String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        var builder = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            int ch = b & 0xff;
            if (isUnreserved(ch)) {
                builder.append((char) ch);
            } else {
                builder.append('%');
                builder.append(Character.toUpperCase(Character.forDigit((ch >> 4) & 0xf, 16)));
                builder.append(Character.toUpperCase(Character.forDigit(ch & 0xf, 16)));
            }
        }
        return builder.toString();
    }

    private static boolean isUnreserved(int ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
            || ch == '-' || ch == '.' || ch == '_' || ch == '~';
    }

    public static String htmlEscape(String value) {
        return value.replace("&", "&amp;")
            .replace("'", "&#x27;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;");
    }

    public record SurfaceForm(String surface, String canonicalUrl, UrlEncoding encoding) {
    }
}
