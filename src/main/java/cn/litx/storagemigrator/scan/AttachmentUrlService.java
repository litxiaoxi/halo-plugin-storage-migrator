package cn.litx.storagemigrator.scan;

import cn.litx.storagemigrator.support.AttachmentPermalinks;
import cn.litx.storagemigrator.support.ExternalUrlSupport;
import cn.litx.storagemigrator.support.Texts;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Resolves attachment URLs (permalink and thumbnails) and lists attachments.
 * Missing status permalinks are computed through the attachment handler in a
 * read-only way; relative paths are completed with the site origin when
 * configured.
 */
@Service
@RequiredArgsConstructor
public class AttachmentUrlService {

    private static final Sort BY_NAME = Sort.by(Sort.Order.asc("metadata.name"));

    private final ReactiveExtensionClient client;
    private final AttachmentService attachmentService;
    private final ExternalUrlSupport externalUrlSupport;

    /** Lists all attachments, including terminating records. */
    public Mono<List<Attachment>> listAllAttachments() {
        return client.listAll(Attachment.class, ListOptions.builder().build(), BY_NAME)
            .collectList();
    }

    /** Resolves the permalink of an attachment, empty when unavailable. */
    public Mono<String> resolvePermalink(Attachment attachment) {
        if (attachment == null) {
            return Mono.empty();
        }
        var permalink = AttachmentPermalinks.resolvePermalink(attachment);
        if (Texts.isNotBlank(permalink)) {
            return Mono.just(permalink);
        }
        return attachmentService.getPermalink(attachment)
            .map(URI::toString)
            .map(AttachmentPermalinks::normalize)
            .filter(Texts::isNotBlank)
            .onErrorResume(error -> Mono.empty());
    }

    /** Thumbnail URLs of an attachment (never null). */
    public static List<String> thumbnailUrls(Attachment attachment) {
        if (attachment == null || attachment.getStatus() == null
            || attachment.getStatus().getThumbnails() == null) {
            return List.of();
        }
        return nonBlankValues(attachment.getStatus().getThumbnails());
    }

    /** Own URLs: permalink plus all thumbnail URLs, deduplicated in order. */
    public Mono<List<String>> ownUrls(Attachment attachment) {
        var fallback = List.copyOf(thumbnailUrls(attachment));
        return resolvePermalink(attachment)
            .map(permalink -> {
                var urls = new LinkedHashSet<String>();
                urls.add(permalink);
                urls.addAll(thumbnailUrls(attachment));
                List<String> result = new ArrayList<>(urls);
                return result;
            })
            .defaultIfEmpty(fallback);
    }

    /**
     * Resolves an old attachment permalink to an absolute http(s) URL using
     * the configured site origin. Empty when it cannot be resolved.
     */
    public Mono<Optional<String>> resolveAbsoluteSourceUrl(Attachment attachment) {
        return resolvePermalink(attachment)
            .map(permalink -> externalUrlSupport.resolveAbsolute(permalink))
            .defaultIfEmpty(Optional.empty());
    }

    public Optional<URI> siteOrigin() {
        return externalUrlSupport.siteOrigin();
    }

    public static List<String> nonBlankValues(Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        var result = new ArrayList<String>();
        for (var value : values.values()) {
            if (Texts.isNotBlank(value)) {
                result.add(value);
            }
        }
        return result;
    }
}
