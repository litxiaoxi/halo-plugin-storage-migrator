package cn.litx.storagemigrator.support;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Optional;

/**
 * Small URL helpers. Only http and https are considered valid absolute URLs.
 */
public final class UrlSupport {

    private UrlSupport() {
    }

    public static Optional<URI> parse(String value) {
        if (Texts.isBlank(value)) {
            return Optional.empty();
        }
        try {
            return Optional.of(new URI(value.strip()));
        } catch (URISyntaxException error) {
            return Optional.empty();
        }
    }

    public static boolean isHttpScheme(URI uri) {
        if (uri == null || uri.getScheme() == null) {
            return false;
        }
        var scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        return "http".equals(scheme) || "https".equals(scheme);
    }

    public static boolean isAbsoluteHttpUrl(URI uri) {
        return uri != null && uri.isAbsolute() && isHttpScheme(uri)
            && uri.getHost() != null && !uri.getHost().isBlank();
    }

    public static boolean hasUserInfo(URI uri) {
        return uri != null && uri.getRawUserInfo() != null;
    }

    /** Effective port for http/https, or -1 when unknown. */
    public static int effectivePort(URI uri) {
        if (uri == null) {
            return -1;
        }
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        if (!isHttpScheme(uri)) {
            return -1;
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /**
     * Checks whether two URIs share scheme, host and effective port exactly.
     * Host comparison is case-insensitive; scheme must be http or https.
     */
    public static boolean sameOrigin(URI left, URI right) {
        if (!isAbsoluteHttpUrl(left) || !isAbsoluteHttpUrl(right)) {
            return false;
        }
        return left.getScheme().equalsIgnoreCase(right.getScheme())
            && left.getHost().equalsIgnoreCase(right.getHost())
            && effectivePort(left) == effectivePort(right);
    }

    /**
     * Canonical origin string ({@code scheme://host[:port]}) with default ports
     * omitted.
     */
    public static String originString(URI uri) {
        if (!isAbsoluteHttpUrl(uri)) {
            throw new IllegalArgumentException("Not an absolute http(s) URL");
        }
        var scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        var host = uri.getHost().toLowerCase(Locale.ROOT);
        var port = effectivePort(uri);
        boolean defaultPort = ("http".equals(scheme) && port == 80)
            || ("https".equals(scheme) && port == 443);
        return defaultPort ? scheme + "://" + host : scheme + "://" + host + ":" + port;
    }

    /** Returns {@code uri} stripped to just its origin. */
    public static URI originUri(URI uri) {
        var origin = URI.create(originString(uri));
        return origin;
    }

    /** Removes query and fragment from an absolute URI string. */
    public static String stripQueryAndFragment(String url) {
        if (url == null) {
            return null;
        }
        var index = firstDelimiter(url);
        return index < 0 ? url : url.substring(0, index);
    }

    private static int firstDelimiter(String url) {
        int query = url.indexOf('?');
        int fragment = url.indexOf('#');
        if (query < 0) {
            return fragment;
        }
        if (fragment < 0) {
            return query;
        }
        return Math.min(query, fragment);
    }
}
