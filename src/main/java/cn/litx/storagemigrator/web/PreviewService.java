package cn.litx.storagemigrator.web;

import cn.litx.storagemigrator.match.UrlMatcher;
import cn.litx.storagemigrator.model.RecordRef;
import cn.litx.storagemigrator.scan.AttachmentLineageService;
import cn.litx.storagemigrator.scan.FieldHit;
import cn.litx.storagemigrator.scan.MigrationSelectionService;
import cn.litx.storagemigrator.scan.RecordScanner;
import cn.litx.storagemigrator.scan.ScanOutcome;
import cn.litx.storagemigrator.support.Ids;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.dto.AttachmentImpact;
import cn.litx.storagemigrator.web.dto.ModelRecordCount;
import cn.litx.storagemigrator.web.dto.PreviewField;
import cn.litx.storagemigrator.web.dto.PreviewRecord;
import cn.litx.storagemigrator.web.dto.PreviewRequest;
import cn.litx.storagemigrator.web.dto.PreviewResponse;
import cn.litx.storagemigrator.web.dto.PreviewSummary;
import cn.litx.storagemigrator.web.dto.SameLineageLiveAttachmentView;
import cn.litx.storagemigrator.web.dto.ScanErrorView;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;

/**
 * Read-only impact preview across all public-API-readable, non-excluded
 * extension records. Never creates tasks, acquires locks or writes anything.
 */
@Service
@RequiredArgsConstructor
public class PreviewService {

    public static final Duration SCAN_TIMEOUT = Duration.ofSeconds(120);
    /** Internal batch size. A selection is split across multiple tasks. */
    public static final int MAX_BATCH_SIZE = 25;

    private final MigrationSelectionService selectionService;
    private final RecordScanner recordScanner;

    public Mono<PreviewResponse> preview(PreviewRequest request) {
        if (request == null) {
            return Mono.error(MigrationException.requestInvalid("body", "required"));
        }
        if (request.getAttachmentNames() != null
            && request.getAttachmentNames().size() > MAX_BATCH_SIZE) {
            return Mono.error(MigrationException.requestInvalid("attachmentNames",
                "must_be_a_batch_of_at_most_" + MAX_BATCH_SIZE));
        }
        boolean rewriteReferences = resolveRewriteReferences(request);
        return previewResolved(request.getSourcePolicyName(),
            request.getTargetPolicyName(), request.getAttachmentNames(), rewriteReferences);
    }

    /**
     * Background-worker entry point: evaluates the complete selection in a
     * single site scan instead of the public endpoint's single-batch limit.
     * Resolves the selection once and returns the same response shape as
     * {@link #preview(PreviewRequest)}.
     */
    public Mono<PreviewResponse> previewSelection(PreviewRequest request) {
        if (request == null) {
            return Mono.error(MigrationException.requestInvalid("body", "required"));
        }
        if (request.getAttachmentNames() == null || request.getAttachmentNames().isEmpty()) {
            return Mono.error(MigrationException.requestInvalid("attachmentNames",
                "must_not_be_empty"));
        }
        boolean rewriteReferences = resolveRewriteReferences(request);
        return previewResolved(request.getSourcePolicyName(),
            request.getTargetPolicyName(), request.getAttachmentNames(), rewriteReferences);
    }

    private static boolean resolveRewriteReferences(PreviewRequest request) {
        return request.getOptions() == null
            || request.getOptions().getRewriteReferences() == null
            || request.getOptions().getRewriteReferences();
    }

    private Mono<PreviewResponse> previewResolved(String sourcePolicyName,
        String targetPolicyName, List<String> attachmentNames, boolean rewriteReferences) {
        return selectionService.resolve(sourcePolicyName, targetPolicyName, attachmentNames)
            .flatMap(selection -> {
                var computedAt = Times.now();
                var patterns = selection.patternBuilder()
                    .build(selection.effectiveUrlsByAttachment());
                var matcher = UrlMatcher.of(patterns);
                if (matcher.isEmpty()) {
                    return Mono.just(emptyResponse(selection, rewriteReferences, computedAt));
                }
                return recordScanner.scan(matcher)
                    .collectList()
                    .map(outcomes -> buildResponse(
                        selection, outcomes, rewriteReferences, computedAt));
            })
            .timeout(SCAN_TIMEOUT);
    }

    /**
     * Validates the complete selection (policy ownership and mapping conflicts)
     * and returns same-lineage live attachments relative to the whole selection.
     * Batched previews call this once before scanning batches so cross-batch
     * conflicts and same-lineage classification match a one-shot preview.
     */
    public Mono<List<SameLineageLiveAttachmentView>> validatePreviewSelection(
        String sourcePolicyName, String targetPolicyName, List<String> attachmentNames) {
        return selectionService.resolve(sourcePolicyName, targetPolicyName, attachmentNames)
            .map(PreviewService::sameLineageViews);
    }

    private static List<SameLineageLiveAttachmentView> sameLineageViews(
        MigrationSelectionService.Selection selection) {
        return selection.catalog().sameLineageLiveAttachments().stream()
            .map(item -> new SameLineageLiveAttachmentView(
                item.attachmentName(), item.lineage(), item.policyName(),
                item.permalink(), AttachmentLineageService.SAME_LINEAGE_REASON))
            .toList();
    }

    private PreviewResponse emptyResponse(MigrationSelectionService.Selection selection,
        boolean rewriteReferences, java.time.Instant computedAt) {
        return buildResponse(selection, List.of(), rewriteReferences, computedAt);
    }

    private PreviewResponse buildResponse(MigrationSelectionService.Selection selection,
        List<ScanOutcome> outcomes, boolean rewriteReferences, java.time.Instant computedAt) {
        var hits = outcomes.stream()
            .filter(ScanOutcome::hasHit)
            .map(ScanOutcome::hit)
            .sorted(Comparator
                .comparing((cn.litx.storagemigrator.scan.ScannedRecord record) ->
                    nullToEmpty(record.record().getGroup()))
                .thenComparing(record -> nullToEmpty(record.record().getVersion()))
                .thenComparing(record -> nullToEmpty(record.record().getKind()))
                .thenComparing(record -> nullToEmpty(record.record().getName())))
            .toList();
        var errors = outcomes.stream()
            .filter(ScanOutcome::failed)
            .map(outcome -> new ScanErrorView(
                outcome.record().getGroup(), outcome.record().getVersion(),
                outcome.record().getKind(), outcome.record().getName(),
                outcome.errorMessage()))
            .toList();
        long presentAttempts = outcomes.stream().filter(outcome -> !outcome.absent()).count();
        if (presentAttempts > 0 && hits.isEmpty() && errors.size() == presentAttempts) {
            // Every single record read failed: surface an internal error so the
            // client can retry instead of showing an empty impact result.
            return emptyResponseAndFail();
        }
        var records = hits.stream()
            .map(hit -> toPreviewRecord(hit, rewriteReferences))
            .toList();
        var modelCounts = countModels(hits.stream().map(hit -> hit.record()).toList());
        int totalReplacements = hits.stream()
            .mapToInt(cn.litx.storagemigrator.scan.ScannedRecord::totalReplacements)
            .sum();
        var summary = new PreviewSummary(
            hits.size(),
            modelCounts,
            rewriteReferences ? totalReplacements : null);
        var impacts = buildAttachmentImpacts(selection, hits);
        var sameLineage = sameLineageViews(selection);
        return new PreviewResponse(
            Times.format(computedAt),
            rewriteReferences,
            summary,
            records,
            impacts,
            sameLineage,
            errors);
    }

    private PreviewResponse emptyResponseAndFail() {
        throw MigrationException.internal(Ids.traceId());
    }

    private PreviewRecord toPreviewRecord(cn.litx.storagemigrator.scan.ScannedRecord scanned,
        boolean rewriteReferences) {
        var ref = scanned.record();
        var record = new PreviewRecord(
            ref.getGroup(), ref.getVersion(), ref.getKind(), ref.getName(),
            scanned.displayLabel(), scanned.permalink(), null);
        if (rewriteReferences) {
            var fields = new ArrayList<PreviewField>();
            for (var field : scanned.fields()) {
                fields.add(new PreviewField(field.path(),
                    new ArrayList<>(field.attachmentNames()), field.replacements()));
            }
            record.setFields(fields);
        }
        return record;
    }

    private List<AttachmentImpact> buildAttachmentImpacts(
        MigrationSelectionService.Selection selection,
        List<cn.litx.storagemigrator.scan.ScannedRecord> hits) {
        var recordsByAttachment = new LinkedHashMap<String, Map<String, RecordRef>>();
        for (var scanned : hits) {
            for (var field : scanned.fields()) {
                for (var attachmentName : field.attachmentNames()) {
                    var map = recordsByAttachment.computeIfAbsent(
                        attachmentName, ignored -> new LinkedHashMap<>());
                    map.putIfAbsent(recordKey(scanned.record()), scanned.record());
                }
            }
        }
        var impacts = new ArrayList<AttachmentImpact>();
        for (var attachment : selection.attachments()) {
            var name = attachment.getMetadata() == null
                ? null : attachment.getMetadata().getName();
            var refs = new ArrayList<>(
                recordsByAttachment.getOrDefault(name, Map.of()).values());
            var displayName = attachment.getSpec() != null
                && Texts.isNotBlank(attachment.getSpec().getDisplayName())
                ? attachment.getSpec().getDisplayName() : name;
            impacts.add(new AttachmentImpact(
                name,
                displayName,
                refs.size(),
                countModels(refs),
                refs.isEmpty()));
        }
        return impacts;
    }

    private static List<ModelRecordCount> countModels(Iterable<RecordRef> refs) {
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

    /** Exposed for reuse and tests. */
    public static Set<String> attachmentNamesOf(List<FieldHit> fields) {
        var names = new LinkedHashSet<String>();
        for (var field : fields) {
            names.addAll(field.attachmentNames());
        }
        return names;
    }
}
