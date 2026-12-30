package cn.litx.storagemigrator.web;

import cn.litx.storagemigrator.model.AttachmentMigrationStatus;
import cn.litx.storagemigrator.policy.PolicyService;
import cn.litx.storagemigrator.scan.AttachmentLineageService;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.support.AttachmentAccessor;
import cn.litx.storagemigrator.support.AttachmentPermalinks;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.dto.AttachmentGroupSummary;
import cn.litx.storagemigrator.web.dto.AttachmentMigrationStateView;
import cn.litx.storagemigrator.web.dto.AttachmentSummary;
import cn.litx.storagemigrator.web.dto.ReferenceStats;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Group;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Queries attachments of a storage policy with in-memory filtering and
 * pagination, enriched with read-only reference statistics and migration
 * state.
 */
@Service
@RequiredArgsConstructor
public class AttachmentQueryService {

    /** Filter value matching attachments without an attachment group. */
    public static final String UNGROUPED_GROUP = "__ungrouped__";

    private static final Set<String> MEDIA_TYPE_CATEGORIES = Set.of("image", "video", "audio");

    private static final Set<String> STATUS_FILTERS = Set.of(
        "unfinished", "migrated", "not_migrated", "in_progress", "failed");

    private final PolicyService policyService;
    private final ReactiveExtensionClient client;
    private final AttachmentAccessor attachmentAccessor;
    private final AttachmentUrlService urlService;
    private final AttachmentLineageService lineageService;
    private final ReferenceStatsService referenceStatsService;
    private final AttachmentMigrationStatusService statusService;

    public Mono<ListResult<AttachmentSummary>> list(String policyName, String keyword,
        String mediaType, String groupName, PageParams pageParams) {
        return list(policyName, keyword, mediaType, groupName, null, pageParams);
    }

    public Mono<ListResult<AttachmentSummary>> list(String policyName, String keyword,
        String mediaType, String groupName, String status, PageParams pageParams) {
        if (pageParams == null || !pageParams.isPaged()) {
            return Mono.error(MigrationException.requestInvalid("page",
                "must_be_a_page_starting_from_1"));
        }
        var policy = Texts.trimToNull(policyName);
        if (policy == null) {
            return Mono.error(MigrationException.requestInvalid("policy", "required"));
        }
        var statusFilter = normalizeStatusFilter(status);
        var normalizedKeyword = Texts.trimToNull(keyword);
        var normalizedMediaType = Texts.trimToNull(mediaType);
        var normalizedGroupName = Texts.trimToNull(groupName);
        return policyService.resolve(policy)
            .flatMap(resolved -> attachmentAccessor.listByPolicy(policy)
                .filter(attachment -> !AttachmentAccessor.isTerminating(attachment))
                .filter(attachment -> matchesKeyword(attachment, normalizedKeyword))
                .filter(attachment -> matchesMediaType(attachment, normalizedMediaType))
                .filter(attachment -> matchesGroup(attachment, normalizedGroupName))
                .collectList()
                .flatMap(filtered -> {
                    if (filtered.isEmpty()) {
                        var emptyPage = pageParams.slice(List.<Attachment>of());
                        return Mono.just(new ListResult<>(
                            emptyPage.getPage(), emptyPage.getSize(),
                            emptyPage.getTotal(), List.<AttachmentSummary>of()));
                    }
                    return urlService.listAllAttachments()
                        .flatMap(allAttachments -> {
                            if (statusFilter == null) {
                                var pageResult = pageParams.slice(filtered);
                                var pageItems = pageResult.getItems();
                                if (pageItems.isEmpty()) {
                                    return Mono.just(emptyResult(pageResult));
                                }
                                return lineageService
                                    .loadLedgers(
                                        AttachmentLineageService.lineagesOf(pageItems))
                                    .flatMap(ledgers -> statusService
                                        .statuses(pageItems, policy, ledgers)
                                        .map(statuses -> toListResult(pageResult, pageItems,
                                            statuses, Map.of(),
                                            lineageService.migrationStates(pageItems,
                                                allAttachments, ledgers))));
                            }
                            return lineageService
                                .loadLedgers(AttachmentLineageService.lineagesOf(filtered))
                                .flatMap(ledgers -> statusService
                                    .statuses(filtered, policy, ledgers)
                                    .flatMap(statuses -> {
                                        var matched = new ArrayList<Attachment>();
                                        for (var attachment : filtered) {
                                            var name = AttachmentAccessor.nameOf(attachment);
                                            var migrationStatus = statuses.getOrDefault(name,
                                                AttachmentMigrationStatus.NOT_MIGRATED);
                                            if (matchesStatusFilter(migrationStatus,
                                                statusFilter)) {
                                                matched.add(attachment);
                                            }
                                        }
                                        var pageResult = pageParams.slice(matched);
                                        var pageItems = pageResult.getItems();
                                        if (pageItems.isEmpty()) {
                                            return Mono.just(emptyResult(pageResult));
                                        }
                                        return Mono.just(toListResult(pageResult, pageItems,
                                            statuses, Map.of(),
                                            lineageService.migrationStates(pageItems,
                                                allAttachments, ledgers)));
                                    }));
                        });
                }));
    }

    /**
     * Computes read-only reference statistics for the requested attachments on
     * demand (used asynchronously by the attachment list UI so page loading is
     * not blocked by a full-site record scan).
     */
    public Mono<Map<String, ReferenceStats>> referenceStats(List<String> attachmentNames) {
        return referenceStats(attachmentNames, false);
    }

    public Mono<Map<String, ReferenceStats>> referenceStats(List<String> attachmentNames,
        boolean refresh) {
        var names = new LinkedHashSet<String>();
        if (attachmentNames != null) {
            for (var raw : attachmentNames) {
                var name = Texts.trimToNull(raw);
                if (name != null) {
                    names.add(name);
                }
            }
        }
        if (names.size() > ReferenceStatsService.MAX_ATTACHMENT_NAMES) {
            return Mono.error(MigrationException.requestInvalid("attachmentNames",
                "must_contain_at_most_" + ReferenceStatsService.MAX_ATTACHMENT_NAMES
                    + "_items"));
        }
        if (names.isEmpty()) {
            return Mono.just(Map.of());
        }
        return Flux.fromIterable(names)
            .flatMapSequential(name -> attachmentAccessor.find(name), 8)
            .collectList()
            .flatMap(optionals -> {
                var selected = new ArrayList<Attachment>();
                for (var optional : optionals) {
                    optional.ifPresent(selected::add);
                }
                if (selected.isEmpty()) {
                    return Mono.just(Map.<String, ReferenceStats>of());
                }
                return urlService.listAllAttachments()
                    .flatMap(allAttachments -> referenceStatsService.statsFor(selected,
                        allAttachments, refresh));
            });
    }

    private static ListResult<AttachmentSummary> emptyResult(
        ListResult<Attachment> pageResult) {
        return new ListResult<>(pageResult.getPage(), pageResult.getSize(),
            pageResult.getTotal(), List.<AttachmentSummary>of());
    }

    private ListResult<AttachmentSummary> toListResult(ListResult<Attachment> pageResult,
        List<Attachment> pageItems, Map<String, AttachmentMigrationStatus> statuses,
        Map<String, ReferenceStats> stats,
        Map<String, AttachmentLineageService.MigrationStateView> states) {
        var summaries = new ArrayList<AttachmentSummary>(pageItems.size());
        for (var attachment : pageItems) {
            var name = AttachmentAccessor.nameOf(attachment);
            var migrationStatus = statuses.getOrDefault(name,
                AttachmentMigrationStatus.NOT_MIGRATED);
            summaries.add(toSummary(attachment, stats.get(name), states.get(name),
                migrationStatus));
        }
        return new ListResult<>(pageResult.getPage(), pageResult.getSize(),
            pageResult.getTotal(), summaries);
    }

    private AttachmentSummary toSummary(Attachment attachment,
        ReferenceStats stats,
        AttachmentLineageService.MigrationStateView state,
        AttachmentMigrationStatus migrationStatus) {
        var spec = attachment.getSpec();
        var status = attachment.getStatus();
        var metadata = attachment.getMetadata();
        var summary = new AttachmentSummary();
        summary.setName(metadata == null ? null : metadata.getName());
        summary.setDisplayName(spec == null ? null : spec.getDisplayName());
        summary.setPolicyName(spec == null ? null : spec.getPolicyName());
        summary.setGroupName(spec == null ? null : spec.getGroupName());
        summary.setOwnerName(spec == null ? null : spec.getOwnerName());
        summary.setMediaType(spec == null ? null : spec.getMediaType());
        summary.setSize(spec == null ? null : spec.getSize());
        summary.setTags(spec == null || spec.getTags() == null
            ? null : new ArrayList<>(spec.getTags()));
        summary.setPermalink(AttachmentPermalinks.resolvePermalink(attachment));
        summary.setThumbnails(status == null || status.getThumbnails() == null
            ? Map.of() : status.getThumbnails());
        summary.setCreationTimestamp(metadata == null
            ? null : Times.format(metadata.getCreationTimestamp()));
        if (stats != null) {
            summary.setReferenceStats(stats);
        }
        if (state != null) {
            summary.setMigrationState(new AttachmentMigrationStateView(
                state.lineage(),
                state.liveSameLineageAttachmentNames(),
                state.latestJobName()));
        }
        summary.setMigrationStatus(migrationStatus);
        return summary;
    }

    /**
     * Normalizes a status filter query value. {@code null}, blank and
     * {@code all} mean no filtering.
     */
    static String normalizeStatusFilter(String raw) {
        var value = Texts.trimToNull(raw);
        if (value == null) {
            return null;
        }
        var normalized = value.toLowerCase(Locale.ROOT);
        if ("all".equals(normalized)) {
            return null;
        }
        if (!STATUS_FILTERS.contains(normalized)) {
            throw MigrationException.requestInvalid("status",
                "must be one of all, unfinished, migrated, not_migrated, in_progress, failed");
        }
        return normalized;
    }

    static boolean matchesStatusFilter(AttachmentMigrationStatus status, String filter) {
        if (filter == null) {
            return true;
        }
        var actual = status == null ? AttachmentMigrationStatus.NOT_MIGRATED : status;
        return switch (filter) {
            case "unfinished" -> actual != AttachmentMigrationStatus.MIGRATED;
            case "migrated" -> actual == AttachmentMigrationStatus.MIGRATED;
            case "not_migrated" -> actual == AttachmentMigrationStatus.NOT_MIGRATED;
            case "in_progress" -> actual == AttachmentMigrationStatus.IN_PROGRESS;
            case "failed" -> actual == AttachmentMigrationStatus.FAILED;
            default -> true;
        };
    }

    private static boolean matchesKeyword(Attachment attachment, String keyword) {
        if (keyword == null) {
            return true;
        }
        var lower = keyword.toLowerCase(Locale.ROOT);
        var name = attachment.getMetadata() == null
            ? null : attachment.getMetadata().getName();
        if (name != null && name.toLowerCase(Locale.ROOT).contains(lower)) {
            return true;
        }
        var displayName = attachment.getSpec() == null
            ? null : attachment.getSpec().getDisplayName();
        return displayName != null && displayName.toLowerCase(Locale.ROOT).contains(lower);
    }

    /**
     * Lists visible attachment groups for filtering, ordered by display name.
     */
    public Mono<List<AttachmentGroupSummary>> listGroups() {
        var options = ListOptions.builder().build();
        return client.listAll(Group.class, options, Sort.by(Sort.Order.asc("metadata.name")))
            .filter(group -> group.getMetadata() != null && !isHidden(group))
            .map(group -> new AttachmentGroupSummary(
                group.getMetadata().getName(),
                group.getSpec() == null || Texts.isBlank(group.getSpec().getDisplayName())
                    ? group.getMetadata().getName()
                    : group.getSpec().getDisplayName()))
            .sort(Comparator.comparing(AttachmentGroupSummary::getDisplayName,
                String.CASE_INSENSITIVE_ORDER))
            .collectList();
    }

    private static boolean isHidden(Group group) {
        var metadata = group.getMetadata();
        if (metadata == null) {
            return false;
        }
        var labels = metadata.getLabels();
        return labels != null && "true".equalsIgnoreCase(labels.get(Group.HIDDEN_LABEL));
    }

    static boolean matchesMediaType(Attachment attachment, String filter) {
        if (filter == null) {
            return true;
        }
        var actual = attachment.getSpec() == null || attachment.getSpec().getMediaType() == null
            ? "" : attachment.getSpec().getMediaType().trim().toLowerCase(Locale.ROOT);
        var value = filter.trim().toLowerCase(Locale.ROOT);
        if (value.endsWith("/*")) {
            value = value.substring(0, value.length() - 2);
        }
        if ("file".equals(value)) {
            return !(actual.startsWith("image/") || actual.startsWith("video/")
                || actual.startsWith("audio/"));
        }
        if (MEDIA_TYPE_CATEGORIES.contains(value)) {
            return actual.startsWith(value + "/");
        }
        return actual.equals(value);
    }

    static boolean matchesGroup(Attachment attachment, String groupName) {
        if (groupName == null) {
            return true;
        }
        var actual = attachment.getSpec() == null
            ? null : Texts.trimToNull(attachment.getSpec().getGroupName());
        if (UNGROUPED_GROUP.equals(groupName)) {
            return actual == null;
        }
        return groupName.equals(actual);
    }
}
