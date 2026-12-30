package cn.litx.storagemigrator.web;

import cn.litx.storagemigrator.match.UrlMatcher;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.scan.AttachmentLineageService;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.scan.RecordScanner;
import cn.litx.storagemigrator.scan.ReferenceScanService;
import cn.litx.storagemigrator.scan.ScanOutcome;
import cn.litx.storagemigrator.support.Digests;
import cn.litx.storagemigrator.web.dto.ModelRecordCount;
import cn.litx.storagemigrator.web.dto.ReferenceStats;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;

/**
 * Computes read-only reference statistics for attachments by reusing the
 * global record scanner with a short-lived in-memory cache.
 */
@Service
@RequiredArgsConstructor
public class ReferenceStatsService {

    public static final Duration CACHE_TTL = Duration.ofMinutes(10);

    /** Upper bound for one user-triggered statistics scan. */
    public static final Duration SCAN_TIMEOUT = Duration.ofSeconds(60);

    /** Maximum attachment names accepted by one statistics request. */
    public static final int MAX_ATTACHMENT_NAMES = 10_000;

    private static final int MAX_CACHE_ENTRIES = 32;

    private static final int SCAN_PAGE_SIZE = 100;

    private final RecordScanner recordScanner;
    private final AttachmentLineageService lineageService;
    private final AttachmentUrlService urlService;
    private final Map<String, CachedStats> cache = new ConcurrentHashMap<>();
    private final Map<String, Mono<Map<String, ReferenceStats>>> inFlight =
        new ConcurrentHashMap<>();

    public Mono<Map<String, ReferenceStats>> statsFor(List<Attachment> attachments,
        List<Attachment> allAttachments) {
        return statsFor(attachments, allAttachments, false);
    }

    /**
     * Computes statistics for the given attachments. Concurrent calls for the
     * same URL set share one scan; {@code refresh} skips the result cache but
     * still joins an ongoing scan.
     */
    public Mono<Map<String, ReferenceStats>> statsFor(List<Attachment> attachments,
        List<Attachment> allAttachments, boolean refresh) {
        if (attachments == null || attachments.isEmpty()) {
            return Mono.just(Map.of());
        }
        return lineageService.buildCatalog(attachments, allAttachments)
            .flatMap(catalog -> {
                var urlsByAttachment = catalog.effectiveUrlsByAttachment();
                var names = new LinkedHashSet<String>(urlsByAttachment.keySet());
                for (var attachment : attachments) {
                    if (attachment.getMetadata() != null) {
                        names.add(attachment.getMetadata().getName());
                    }
                }
                var signature = signature(urlService.siteOrigin(), urlsByAttachment, names);
                if (!refresh) {
                    var cached = cache.get(signature);
                    if (cached != null && cached.expiresAt().isAfter(Instant.now())) {
                        return Mono.just(cached.stats());
                    }
                }
                var shared = inFlight.get(signature);
                if (shared != null) {
                    return shared;
                }
                var matcher = UrlMatcher.of(
                    new cn.litx.storagemigrator.match.UrlPatternBuilder(urlService.siteOrigin())
                        .build(urlsByAttachment));
                Mono<Map<String, ReferenceStats>> scan = matcher.isEmpty()
                    ? Mono.just(aggregate(List.of(), names))
                    : recordScanner.scanPaged(matcher, SCAN_PAGE_SIZE)
                        .collectList()
                        .map(outcomes -> {
                            var errors = outcomes.stream()
                                .filter(ScanOutcome::failed)
                                .map(ScanOutcome::record)
                                .toList();
                            if (!errors.isEmpty()) {
                                throw ReferenceScanService.scanFailed(
                                    new ReferenceScanService.ScanResult(List.of(), errors,
                                        java.util.Set.of()));
                            }
                            return aggregate(outcomes, names);
                        })
                        .timeout(SCAN_TIMEOUT);
                var created = scan
                    .doOnNext(stats -> remember(signature, stats))
                    .cache();
                var existing = inFlight.putIfAbsent(signature, created);
                if (existing != null) {
                    return existing;
                }
                return created
                    .doFinally(signal -> inFlight.remove(signature, created));
            });
    }

    private Map<String, ReferenceStats> aggregate(List<ScanOutcome> outcomes,
        Iterable<String> attachmentNames) {
        var recordsByAttachment = new LinkedHashMap<String, Map<String, RecordRef>>();
        for (var outcome : outcomes) {
            if (!outcome.hasHit()) {
                continue;
            }
            var scanned = outcome.hit();
            for (var field : scanned.fields()) {
                for (var attachmentName : field.attachmentNames()) {
                    var map = recordsByAttachment.computeIfAbsent(
                        attachmentName, ignored -> new LinkedHashMap<>());
                    map.putIfAbsent(recordKey(scanned.record()), scanned.record());
                }
            }
        }
        var stats = new LinkedHashMap<String, ReferenceStats>();
        for (var name : attachmentNames) {
            var refs = new ArrayList<>(
                recordsByAttachment.getOrDefault(name, Map.of()).values());
            stats.put(name, new ReferenceStats(refs.size(), countModels(refs)));
        }
        return stats;
    }


    private static List<ModelRecordCount> countModels(List<RecordRef> refs) {
        var counts = new TreeMap<String, ModelRecordCount>();
        for (var ref : refs) {
            var key = recordModelKey(ref);
            var count = counts.get(key);
            if (count == null) {
                count = new ModelRecordCount(ref.getGroup(), ref.getVersion(), ref.getKind(), 0);
                counts.put(key, count);
            }
            count.setRecordCount(count.getRecordCount() + 1);
        }
        return new ArrayList<>(counts.values());
    }


    private void remember(String signature, Map<String, ReferenceStats> stats) {
        Instant now = Instant.now();
        cache.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
        while (cache.size() >= MAX_CACHE_ENTRIES) {
            var oldest = cache.entrySet().stream()
                .min(java.util.Comparator.comparing(entry -> entry.getValue().expiresAt()))
                .orElse(null);
            if (oldest == null) {
                break;
            }
            cache.remove(oldest.getKey(), oldest.getValue());
        }
        cache.put(signature, new CachedStats(now.plus(CACHE_TTL), Map.copyOf(stats)));
        cache.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
    }

    private static String signature(java.util.Optional<java.net.URI> origin,
        Map<String, List<String>> urlsByAttachment, Iterable<String> attachmentNames) {
        var builder = new StringBuilder();
        builder.append(origin.map(Object::toString).orElse("")).append('\n');
        for (var entry : urlsByAttachment.entrySet()) {
            builder.append(entry.getKey()).append('=');
            builder.append(String.join("|", entry.getValue())).append('\n');
        }
        builder.append("--names--\n");
        for (var name : attachmentNames) {
            builder.append(name).append('\n');
        }
        return Digests.sha256Hex(builder.toString());
    }

    private static String recordModelKey(RecordRef ref) {
        return nullToEmpty(ref.getGroup()) + "\u0000" + nullToEmpty(ref.getVersion())
            + "\u0000" + nullToEmpty(ref.getKind());
    }

    private static String recordKey(RecordRef ref) {
        return recordModelKey(ref) + "\u0000" + nullToEmpty(ref.getName());
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private record CachedStats(Instant expiresAt, Map<String, ReferenceStats> stats) {
    }
}
