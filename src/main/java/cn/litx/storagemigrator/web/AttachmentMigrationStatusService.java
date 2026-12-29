package cn.litx.storagemigrator.web;

import cn.litx.storagemigrator.extension.AttachmentMigrationState;
import cn.litx.storagemigrator.extension.MigrationItem;
import cn.litx.storagemigrator.extension.MigrationJob;
import cn.litx.storagemigrator.model.AttachmentMigrationStatus;
import cn.litx.storagemigrator.model.JobPhase;
import cn.litx.storagemigrator.model.UploadState;
import cn.litx.storagemigrator.scan.AttachmentLineageService;
import cn.litx.storagemigrator.support.Texts;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Queries;

/**
 * Derives the migration status of attachments from the URL history ledger,
 * migration items and job phases. Ledgers are fetched by the lineages of the
 * given candidates, items/job phases are cached briefly per source policy, and
 * all reads go directly to the extension store so freshly persisted states are
 * observed consistently.
 */
@Service
@RequiredArgsConstructor
public class AttachmentMigrationStatusService {

    private static final Set<UploadState> IN_FLIGHT_STATES = Set.of(
        UploadState.PENDING,
        UploadState.UPLOADING,
        UploadState.UPLOADED,
        UploadState.VERIFYING);

    private static final Set<UploadState> FAILED_STATES = Set.of(
        UploadState.FAILED,
        UploadState.ABANDONED);

    /** Short TTL for the policy-scoped item/job snapshot shared across list pages. */
    private static final long SCAN_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(2);

    /** Maximum number of policy-scoped snapshots kept in the scan cache. */
    private static final int MAX_SCAN_CACHE_ENTRIES = 16;

    private static final String ALL_POLICIES_KEY = "\u0000all";

    private static final Sort BY_NAME = Sort.by(Sort.Order.asc("metadata.name"));

    private final ReactiveExtensionClient client;
    private final AttachmentLineageService lineageService;
    private final Map<String, ScanSnapshot> scanCache = new ConcurrentHashMap<>();

    public Mono<Map<String, AttachmentMigrationStatus>> statuses(List<Attachment> candidates,
        String sourcePolicyName) {
        if (candidates == null || candidates.isEmpty()) {
            return Mono.just(Map.of());
        }
        return lineageService.loadLedgers(AttachmentLineageService.lineagesOf(candidates))
            .flatMap(ledgers -> statuses(candidates, sourcePolicyName, ledgers));
    }

    /**
     * Resolves statuses using already loaded ledgers keyed by lineage (or
     * ledger name).
     */
    public Mono<Map<String, AttachmentMigrationStatus>> statuses(List<Attachment> candidates,
        String sourcePolicyName, Map<String, AttachmentMigrationState> ledgers) {
        if (candidates == null || candidates.isEmpty()) {
            return Mono.just(Map.of());
        }
        var safeLedgers = ledgers == null
            ? Map.<String, AttachmentMigrationState>of() : ledgers;
        var lineageByName = new LinkedHashMap<String, String>();
        for (var attachment : candidates) {
            var name = nameOf(attachment);
            if (name == null) {
                continue;
            }
            var lineage = AttachmentLineageService.lineageOf(attachment);
            if (Texts.isNotBlank(lineage)) {
                lineageByName.put(name, lineage);
            }
        }
        return loadScan(sourcePolicyName).map(scan -> {
            var itemsByName = new HashMap<String, List<MigrationItem>>();
            for (var item : scan.items()) {
                var attachmentName = item.getSpec() == null
                    ? null : Texts.trimToNull(item.getSpec().getAttachmentName());
                if (attachmentName == null) {
                    continue;
                }
                itemsByName.computeIfAbsent(attachmentName, ignored -> new ArrayList<>())
                    .add(item);
            }
            var result = new LinkedHashMap<String, AttachmentMigrationStatus>();
            for (var attachment : candidates) {
                var name = nameOf(attachment);
                if (name == null) {
                    continue;
                }
                var lineage = lineageByName.get(name);
                var ledger = lineage == null ? null : safeLedgers.get(lineage);
                result.put(name, resolveStatus(name, ledger, itemsByName.get(name),
                    scan.jobPhases()));
            }
            return result;
        });
    }

    /**
     * Drops all cached policy scans so the next request observes fresh item
     * and job phase state.
     */
    public void invalidateScanCache() {
        scanCache.clear();
    }

    private Mono<ScanSnapshot> loadScan(String sourcePolicyName) {
        var key = sourcePolicyName == null ? ALL_POLICIES_KEY : sourcePolicyName;
        var now = System.nanoTime();
        var cached = scanCache.get(key);
        if (cached != null) {
            if (now - cached.loadedAtNanos() < SCAN_CACHE_TTL_NANOS) {
                return Mono.just(cached);
            }
            scanCache.remove(key, cached);
        }
        pruneExpired(now);
        var options = sourcePolicyName == null
            ? ListOptions.builder().build()
            : ListOptions.builder()
                .fieldQuery(Queries.equal("spec.sourcePolicyName", sourcePolicyName))
                .build();
        return client.listAll(MigrationItem.class, options, BY_NAME)
            .filter(item -> item.getSpec() != null
                && (sourcePolicyName == null
                    || sourcePolicyName.equals(item.getSpec().getSourcePolicyName())))
            .collectList()
            .flatMap(items -> loadJobPhases(items)
                .map(jobPhases -> new ScanSnapshot(sourcePolicyName, System.nanoTime(),
                    items, jobPhases)))
            .doOnNext(snapshot -> {
                var putAt = System.nanoTime();
                pruneExpired(putAt);
                if (scanCache.size() >= MAX_SCAN_CACHE_ENTRIES) {
                    scanCache.clear();
                }
                scanCache.put(key, snapshot);
            });
    }

    private void pruneExpired(long nowNanos) {
        scanCache.entrySet().removeIf(entry ->
            nowNanos - entry.getValue().loadedAtNanos() >= SCAN_CACHE_TTL_NANOS);
    }

    private Mono<Map<String, JobPhase>> loadJobPhases(List<MigrationItem> items) {
        var jobNames = new LinkedHashSet<String>();
        for (var item : items) {
            if (item.getSpec() != null && Texts.isNotBlank(item.getSpec().getJobName())) {
                jobNames.add(item.getSpec().getJobName());
            }
        }
        if (jobNames.isEmpty()) {
            return Mono.just(Map.of());
        }
        return Flux.fromIterable(jobNames)
            .flatMap(jobName -> client.fetch(MigrationJob.class, jobName)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .map(job -> Map.entry(jobName, job)), 8)
            .collectList()
            .map(entries -> {
                var jobPhases = new HashMap<String, JobPhase>();
                for (var entry : entries) {
                    if (entry.getValue().isEmpty()) {
                        continue;
                    }
                    var job = entry.getValue().get();
                    var phase = job.getStatus() == null ? null : job.getStatus().getPhase();
                    if (phase != null) {
                        jobPhases.put(entry.getKey(), phase);
                    }
                }
                return jobPhases;
            });
    }

    static AttachmentMigrationStatus resolveStatus(String attachmentName,
        AttachmentMigrationState ledger, List<MigrationItem> items,
        Map<String, JobPhase> jobPhases) {
        var latestItem = latestItem(items);
        if (isInProgress(latestItem, jobPhases)) {
            return AttachmentMigrationStatus.IN_PROGRESS;
        }
        if (hasLiveGeneration(attachmentName, ledger)) {
            return AttachmentMigrationStatus.MIGRATED;
        }
        if (isFailed(latestItem)) {
            return AttachmentMigrationStatus.FAILED;
        }
        return AttachmentMigrationStatus.NOT_MIGRATED;
    }

    private static boolean isInProgress(MigrationItem item, Map<String, JobPhase> jobPhases) {
        if (item == null || item.getStatus() == null || item.getSpec() == null) {
            return false;
        }
        var state = item.getStatus().getUploadState();
        if (state == null || !IN_FLIGHT_STATES.contains(state)) {
            return false;
        }
        var jobName = item.getSpec().getJobName();
        var phase = jobName == null || jobPhases == null ? null : jobPhases.get(jobName);
        return phase != null && !phase.isTerminal();
    }

    private static boolean isFailed(MigrationItem item) {
        if (item == null || item.getStatus() == null) {
            return false;
        }
        var state = item.getStatus().getUploadState();
        return state != null && FAILED_STATES.contains(state);
    }

    private static boolean hasLiveGeneration(String attachmentName,
        AttachmentMigrationState ledger) {
        if (ledger == null || ledger.getSpec() == null
            || ledger.getSpec().getGenerations() == null) {
            return false;
        }
        for (var generation : ledger.getSpec().getGenerations()) {
            if (generation == null || Boolean.TRUE.equals(generation.getRevoked())) {
                continue;
            }
            if (attachmentName.equals(generation.getSourceAttachmentName())
                || attachmentName.equals(generation.getAttachmentName())) {
                return true;
            }
        }
        return false;
    }

    private static MigrationItem latestItem(List<MigrationItem> items) {
        if (items == null || items.isEmpty()) {
            return null;
        }
        return items.stream()
            .max(Comparator.comparing(AttachmentMigrationStatusService::createdAt)
                .thenComparing(AttachmentMigrationStatusService::nameOf))
            .orElse(null);
    }

    private static Instant createdAt(MigrationItem item) {
        var created = item.getMetadata() == null
            ? null : item.getMetadata().getCreationTimestamp();
        return created == null ? Instant.EPOCH : created;
    }

    private static String nameOf(Extension extension) {
        return extension == null || extension.getMetadata() == null
            ? null : extension.getMetadata().getName();
    }

    private record ScanSnapshot(String sourcePolicyName, long loadedAtNanos,
        List<MigrationItem> items, Map<String, JobPhase> jobPhases) {
    }
}
