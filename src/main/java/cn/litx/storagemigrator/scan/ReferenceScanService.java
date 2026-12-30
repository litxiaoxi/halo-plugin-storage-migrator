package cn.litx.storagemigrator.scan;

import cn.litx.storagemigrator.match.UrlMatcher;
import cn.litx.storagemigrator.match.UrlPatternBuilder;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.support.Texts;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * Zero-reference scan over all public-API readable non-excluded extension
 * records (implementation §6.4, §6.2). Reuses the P2 scanner and URL matching
 * core; supports both existence-only checks and full record/field hit details
 * (used by the health check residual reference scan and cleanup preview).
 */
@Service
@RequiredArgsConstructor
public class ReferenceScanService {

    private static final String DEFAULT_PATTERN_OWNER = "reference";

    private final RecordScanner recordScanner;
    private final AttachmentUrlService urlService;

    /**
     * Whether any non-excluded record's rewriteable fields reference any URL.
     * Stops at the first hit instead of collecting the whole scan result.
     */
    public Mono<Boolean> isAnyReferenced(Collection<String> urls) {
        if (urls == null) {
            return Mono.just(false);
        }
        var targets = new LinkedHashSet<String>();
        for (var url : urls) {
            if (Texts.isNotBlank(url)) {
                targets.add(url.strip());
            }
        }
        if (targets.isEmpty()) {
            return Mono.just(false);
        }
        var patterns = new UrlPatternBuilder(urlService.siteOrigin())
            .build(Map.of(DEFAULT_PATTERN_OWNER, targets));
        if (patterns.isEmpty()) {
            return Mono.just(false);
        }
        var matcher = UrlMatcher.of(patterns);
        if (matcher.isEmpty()) {
            return Mono.just(false);
        }
        return recordScanner.scan(matcher).any(ScanOutcome::hasHit);
    }

    /**
     * Scans all non-excluded records for references to the given URLs and
     * returns the hit records (with field paths) and read errors. Record
     * contents are never returned.
     */
    public Mono<ScanResult> scanReferences(Collection<String> urls) {
        if (urls == null) {
            return Mono.just(ScanResult.empty());
        }
        var targets = new LinkedHashSet<String>();
        for (var url : urls) {
            if (Texts.isNotBlank(url)) {
                targets.add(url.strip());
            }
        }
        if (targets.isEmpty()) {
            return Mono.just(ScanResult.empty());
        }
        return scanByName(Map.of(DEFAULT_PATTERN_OWNER, targets));
    }

    /**
     * Scans all non-excluded records for references to URL groups keyed by an
     * arbitrary owner name (for example the migration item name). The result
     * reports which owner keys were referenced.
     */
    public Mono<ScanResult> scanByName(Map<String, ? extends Collection<String>> urlsByName) {
        if (urlsByName == null || urlsByName.isEmpty()) {
            return Mono.just(ScanResult.empty());
        }
        var cleaned = new LinkedHashMap<String, List<String>>();
        for (var entry : urlsByName.entrySet()) {
            var owner = entry.getKey();
            if (Texts.isBlank(owner) || entry.getValue() == null) {
                continue;
            }
            var targets = new ArrayList<String>();
            for (var url : entry.getValue()) {
                if (Texts.isNotBlank(url)) {
                    targets.add(url.strip());
                }
            }
            if (!targets.isEmpty()) {
                cleaned.put(owner, targets);
            }
        }
        if (cleaned.isEmpty()) {
            return Mono.just(ScanResult.empty());
        }
        var builder = new UrlPatternBuilder(urlService.siteOrigin());
        var patterns = builder.build(cleaned);
        if (patterns.isEmpty()) {
            return Mono.just(ScanResult.empty());
        }
        var matcher = UrlMatcher.of(patterns);
        if (matcher.isEmpty()) {
            return Mono.just(ScanResult.empty());
        }
        var requestedOwners = cleaned.keySet();
        return recordScanner.scan(matcher)
            .collectList()
            .map(outcomes -> {
                var hits = new ArrayList<ScannedRecord>();
                var errors = new ArrayList<RecordRef>();
                var matchedOwners = new LinkedHashSet<String>();
                for (var outcome : outcomes) {
                    if (outcome.hasHit()) {
                        hits.add(outcome.hit());
                        for (var name : outcome.hit().attachmentNames()) {
                            if (requestedOwners.contains(name)) {
                                matchedOwners.add(name);
                            }
                        }
                    } else if (outcome.failed()) {
                        errors.add(outcome.record());
                    }
                }
                return new ScanResult(hits, errors, matchedOwners);
            });
    }

    /** Outcome of a reference scan. */
    public record ScanResult(List<ScannedRecord> hits, List<RecordRef> errors,
        Set<String> matchedOwners) {

        public ScanResult {
            hits = hits == null ? List.of() : List.copyOf(hits);
            errors = errors == null ? List.of() : List.copyOf(errors);
            matchedOwners = matchedOwners == null
                ? Set.of() : Set.copyOf(matchedOwners);
        }

        public static ScanResult empty() {
            return new ScanResult(List.of(), List.of(), Set.of());
        }

        public boolean referenced() {
            return !hits.isEmpty();
        }

        /** Whether any whole-model or per-record read failed during the scan. */
        public boolean hasErrors() {
            return !errors.isEmpty();
        }
    }

    /**
     * Builds the error thrown when a reference scan reports read failures:
     * reference state is unknown, so callers must abort cleanup and keep
     * attachments instead of treating them as unreferenced.
     */
    public static IllegalStateException scanFailed(ScanResult result) {
        var errors = result == null ? List.<RecordRef>of() : result.errors();
        var summary = errors.stream()
            .limit(3)
            .map(ReferenceScanService::recordLabel)
            .collect(Collectors.joining("; "));
        return new IllegalStateException("引用扫描失败（" + errors.size()
            + " 条记录读取失败），引用状态未知，已中止清理并保留附件"
            + (Texts.isBlank(summary) ? "" : ": " + summary));
    }

    /** Human-readable locator of a record or whole-model scan error. */
    public static String recordLabel(RecordRef ref) {
        if (ref == null) {
            return "*";
        }
        return Texts.defaultIfBlank(ref.getGroup(), "core") + "/"
            + Texts.defaultIfBlank(ref.getVersion(), "*") + "/"
            + Texts.defaultIfBlank(ref.getKind(), "*") + "/"
            + Texts.defaultIfBlank(ref.getName(), "*");
    }
}
