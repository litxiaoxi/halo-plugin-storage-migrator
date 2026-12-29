package cn.litx.storagemigrator.support;

import java.net.URI;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import run.halo.app.infra.ExternalUrlSupplier;

/**
 * Wrapper around Halo's {@link ExternalUrlSupplier}. {@code getRaw()} has
 * priority; {@code get()} is only usable when it returns an absolute http(s)
 * URL (it returns {@code "/"} when {@code use-absolute-permalink=false}).
 */
@Component
@RequiredArgsConstructor
public class ExternalUrlSupport {

    private final ExternalUrlSupplier externalUrlSupplier;

    /**
     * Resolves the site's absolute external origin, or empty when no absolute
     * external address is configured.
     */
    public Optional<URI> siteOrigin() {
        try {
            var raw = externalUrlSupplier.getRaw();
            if (raw != null) {
                var origin = toOrigin(raw.toURI());
                if (origin.isPresent()) {
                    return origin;
                }
            }
        } catch (Exception ignored) {
            // Fall through to the resolved external URL.
        }
        try {
            var resolved = externalUrlSupplier.get();
            if (resolved != null) {
                return toOrigin(resolved);
            }
        } catch (Exception ignored) {
            // Treat as unavailable.
        }
        return Optional.empty();
    }

    private Optional<URI> toOrigin(URI uri) {
        if (!UrlSupport.isAbsoluteHttpUrl(uri)) {
            return Optional.empty();
        }
        return Optional.of(UrlSupport.originUri(uri));
    }

    /**
     * Resolves an attachment permalink or relative path to an absolute URL
     * using the site origin. Absolute http(s) URLs are returned unchanged;
     * relative paths require a configured site origin.
     */
    public Optional<String> resolveAbsolute(String url) {
        if (Texts.isBlank(url)) {
            return Optional.empty();
        }
        var trimmed = url.strip();
        var parsed = UrlSupport.parse(trimmed);
        if (parsed.isPresent() && parsed.get().isAbsolute()) {
            if (UrlSupport.isAbsoluteHttpUrl(parsed.get())) {
                return Optional.of(parsed.get().toString());
            }
            return Optional.empty();
        }
        return siteOrigin().map(origin -> {
            if (trimmed.startsWith("/")) {
                return origin.toString() + trimmed;
            }
            return origin.toString() + "/" + trimmed;
        });
    }

    /** Whether the given URI belongs to the configured site origin. */
    public boolean isSiteOrigin(URI uri) {
        return siteOrigin().map(origin -> UrlSupport.sameOrigin(origin, uri)).orElse(false);
    }

    /** Whether the given absolute URL belongs to the configured site origin. */
    public boolean isSiteOrigin(String url) {
        if (Texts.isBlank(url)) {
            return false;
        }
        return UrlSupport.parse(url).map(this::isSiteOrigin).orElse(false);
    }
}
