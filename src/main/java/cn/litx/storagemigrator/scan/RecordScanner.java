package cn.litx.storagemigrator.scan;

import cn.litx.storagemigrator.match.UrlMatcher;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.support.ExcludedModels;
import cn.litx.storagemigrator.support.Texts;
import java.util.Comparator;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;

/**
 * Read-only scanner over every registered extension model via Halo's public
 * extension APIs. Excluded models/records are skipped; no business state
 * filtering is applied (published, recycled, historical snapshots and drafts
 * are all scanned). Per-record read failures are returned as error outcomes
 * so callers can continue or fail the request when every read failed.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecordScanner {

    public static final int SCAN_CONCURRENCY = 8;

    /** Sentinel record name used for whole-model list failures. */
    public static final String WHOLE_MODEL_ERROR_RECORD_NAME = "*";

    private static final Sort BY_NAME = Sort.by(Sort.Order.asc("metadata.name"));

    private final SchemeManager schemeManager;
    private final ReactiveExtensionClient client;

    /** Scans all non-excluded models and records. */
    public Flux<ScanOutcome> scan(UrlMatcher matcher) {
        if (matcher == null || matcher.isEmpty()) {
            return Flux.empty();
        }
        var schemes = schemeManager.schemes().stream()
            .filter(scheme -> !ExcludedModels.isExcludedModel(scheme))
            .sorted(Comparator
                .comparing((Scheme scheme) -> nullToEmpty(scheme.groupVersionKind().group()))
                .thenComparing(scheme -> nullToEmpty(scheme.groupVersionKind().version()))
                .thenComparing(scheme -> nullToEmpty(scheme.groupVersionKind().kind())))
            .toList();
        return Flux.fromIterable(schemes)
            .concatMap(scheme -> scanScheme(scheme, matcher));
    }

    /**
     * Like {@link #scan(UrlMatcher)}, but reads each model page-by-page instead
     * of one record at a time. Intended for user-triggered statistics, where a
     * bounded number of bulk reads is preferable to many point reads.
     */
    public Flux<ScanOutcome> scanPaged(UrlMatcher matcher, int pageSize) {
        if (matcher == null || matcher.isEmpty()) {
            return Flux.empty();
        }
        int size = Math.max(1, pageSize);
        var schemes = schemeManager.schemes().stream()
            .filter(scheme -> !ExcludedModels.isExcludedModel(scheme))
            .sorted(Comparator
                .comparing((Scheme scheme) -> nullToEmpty(scheme.groupVersionKind().group()))
                .thenComparing(scheme -> nullToEmpty(scheme.groupVersionKind().version()))
                .thenComparing(scheme -> nullToEmpty(scheme.groupVersionKind().kind())))
            .toList();
        return Flux.fromIterable(schemes)
            .concatMap(scheme -> scanSchemePaged(scheme, matcher, size));
    }

    private Flux<ScanOutcome> scanSchemePaged(Scheme scheme, UrlMatcher matcher, int size) {
        var gvk = scheme.groupVersionKind();
        return scanSchemePage(scheme, gvk, matcher, size, 0)
            .onErrorResume(error -> {
                log.warn("Failed to page-scan model {}/{}/{}: {}", gvk.group(),
                    gvk.kind(), gvk.version(), error.toString());
                return Flux.just(ScanOutcome.error(
                    new RecordRef(gvk.group(), gvk.version(), gvk.kind(),
                        WHOLE_MODEL_ERROR_RECORD_NAME),
                    safeMessage(error)));
            });
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Flux<ScanOutcome> scanSchemePage(Scheme scheme, GroupVersionKind gvk,
        UrlMatcher matcher, int size, int page) {
        // Call through the raw type so typed models are not cast to Unstructured
        // by the generic return type; scanListed handles both shapes.
        ReactiveExtensionClient rawClient = client;
        Class rawType = scheme.type();
        return ((Mono<?>) rawClient.listBy(rawType, ListOptions.builder().build(),
                PageRequestImpl.of(page + 1, size, BY_NAME)))
            .flatMapMany(value -> {
                var result = (ListResult) value;
                var current = Flux.fromIterable(result.getItems())
                    .map(item -> scanListed(gvk, item, matcher));
                if (result.hasNext()) {
                    return current.concatWith(
                        scanSchemePage(scheme, gvk, matcher, size, page + 1));
                }
                return current;
            });
    }

    private ScanOutcome scanListed(GroupVersionKind gvk, Object item, UrlMatcher matcher) {
        var name = item instanceof run.halo.app.extension.Extension extension
            && extension.getMetadata() != null
            ? extension.getMetadata().getName() : null;
        if (Texts.isBlank(name)) {
            return ScanOutcome.noHit(new RecordRef(gvk.group(), gvk.version(), gvk.kind(),
                WHOLE_MODEL_ERROR_RECORD_NAME));
        }
        var ref = new RecordRef(gvk.group(), gvk.version(), gvk.kind(), name);
        if (ExcludedModels.isExcludedGvk(gvk, ref.getName())) {
            return ScanOutcome.noHit(ref);
        }
        Unstructured record;
        if (item instanceof Unstructured unstructured) {
            record = unstructured;
        } else {
            // Typed extension models still expose their full document here.
            Map<?, ?> data = Unstructured.OBJECT_MAPPER.convertValue(item, Map.class);
            record = new Unstructured((Map) data);
        }
        return scanRecord(record, ref, matcher);
    }

    private Flux<ScanOutcome> scanScheme(Scheme scheme, UrlMatcher matcher) {
        var gvk = scheme.groupVersionKind();
        return listNames(scheme)
            .flatMapSequential(name -> {
                if (Texts.isBlank(name)) {
                    return Mono.empty();
                }
                var ref = new RecordRef(gvk.group(), gvk.version(), gvk.kind(), name);
                if (ExcludedModels.isExcludedGvk(gvk, name)) {
                    return Mono.empty();
                }
                return fetchAndScan(gvk, ref, matcher);
            }, SCAN_CONCURRENCY)
            .onErrorResume(error -> Flux.just(ScanOutcome.error(
                new RecordRef(gvk.group(), gvk.version(), gvk.kind(),
                    WHOLE_MODEL_ERROR_RECORD_NAME),
                safeMessage(error))));
    }

    /**
     * Re-reads and scans one previously listed record, used to retry failed
     * per-record reads without rescanning the whole site.
     */
    public Mono<ScanOutcome> scanOne(RecordRef ref, UrlMatcher matcher) {
        if (ref == null || Texts.isBlank(ref.getName()) || Texts.isBlank(ref.getVersion())
            || Texts.isBlank(ref.getKind())) {
            return Mono.empty();
        }
        var gvk = new GroupVersionKind(nullToEmpty(ref.getGroup()), ref.getVersion(),
            ref.getKind());
        if (ExcludedModels.isExcludedGvk(gvk, ref.getName())) {
            return Mono.just(ScanOutcome.noHit(ref));
        }
        return fetchAndScan(gvk, ref, matcher);
    }

    private Mono<ScanOutcome> fetchAndScan(GroupVersionKind gvk, RecordRef ref,
        UrlMatcher matcher) {
        return client.fetch(gvk, ref.getName())
            .map(record -> scanRecord(record, ref, matcher))
            .switchIfEmpty(Mono.just(ScanOutcome.absent(ref)))
            .onErrorResume(error -> {
                log.warn("Failed to read {} {}/{}/{} during scan: {}",
                    "record", ref.getGroup(), ref.getKind(), ref.getName(),
                    error.getClass().getSimpleName());
                return Mono.just(ScanOutcome.error(ref, safeMessage(error)));
            });
    }

    private ScanOutcome scanRecord(run.halo.app.extension.Unstructured record, RecordRef ref,
        UrlMatcher matcher) {
        if (record == null || record.getData() == null || ExcludedModels.isExcluded(record)) {
            return ScanOutcome.noHit(ref);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = record.getData();
        var hits = RecordContentScanner.scan(data, matcher);
        if (hits.isEmpty()) {
            return ScanOutcome.noHit(ref);
        }
        int total = hits.stream().mapToInt(FieldHit::replacements).sum();
        if (total <= 0) {
            return ScanOutcome.noHit(ref);
        }
        var scanned = new ScannedRecord(ref,
            RecordContentScanner.extractDisplayLabel(data),
            RecordContentScanner.extractPermalink(data),
            hits, total);
        return ScanOutcome.hit(scanned);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Flux<String> listNames(Scheme scheme) {
        Class type = scheme.type();
        @SuppressWarnings("unchecked")
        Flux<String> names = (Flux<String>) (Flux<?>) client.listAllNames(
            type, ListOptions.builder().build(), BY_NAME);
        return names.onErrorResume(error -> {
            log.warn("Failed to list names of model {}/{}/{} during scan: {}",
                scheme.groupVersionKind().group(), scheme.groupVersionKind().version(),
                scheme.groupVersionKind().kind(), error.getClass().getSimpleName());
            return Flux.error(error);
        });
    }

    private static String safeMessage(Throwable error) {
        if (error == null) {
            return "read_failed";
        }
        var simpleName = error.getClass().getSimpleName();
        return Texts.isBlank(simpleName) ? "read_failed" : "read_failed: " + simpleName;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }


}
