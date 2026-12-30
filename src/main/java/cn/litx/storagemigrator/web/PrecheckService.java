package cn.litx.storagemigrator.web;

import cn.litx.storagemigrator.http.SafeAttachmentHttpClient;
import cn.litx.storagemigrator.model.PrecheckResult;
import cn.litx.storagemigrator.policy.PolicyCompatibilityService;
import cn.litx.storagemigrator.scan.AttachmentUrlService;
import cn.litx.storagemigrator.scan.MigrationSelectionService;
import cn.litx.storagemigrator.support.Times;
import cn.litx.storagemigrator.web.dto.PrecheckItem;
import cn.litx.storagemigrator.web.dto.PrecheckRequest;
import cn.litx.storagemigrator.web.dto.PrecheckResponse;
import cn.litx.storagemigrator.web.dto.PrecheckSummary;
import cn.litx.storagemigrator.web.dto.SourceWarning;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;

/**
 * Read-only target policy compatibility precheck.
 */
@Service
@RequiredArgsConstructor
public class PrecheckService {

    public static final String SOURCE_UNREACHABLE = "SOURCE_UNREACHABLE";
    public static final String SOURCE_UNRESOLVED = "SOURCE_UNRESOLVED";
    public static final Duration SOURCE_PROBE_TIMEOUT = Duration.ofSeconds(8);
    public static final Duration PRECHECK_TIMEOUT = Duration.ofSeconds(45);
    /** Internal batch size. Larger selections are processed as multiple tasks. */
    public static final int MAX_BATCH_SIZE = 25;
    private static final int PROBE_CONCURRENCY = 6;

    private final MigrationSelectionService selectionService;
    private final PolicyCompatibilityService compatibilityService;
    private final AttachmentUrlService urlService;
    private final SafeAttachmentHttpClient safeHttpClient;

    public Mono<PrecheckResponse> precheck(PrecheckRequest request) {
        if (request == null) {
            return Mono.error(MigrationException.requestInvalid("body", "required"));
        }
        if (request.getAttachmentNames() != null
            && request.getAttachmentNames().size() > MAX_BATCH_SIZE) {
            return Mono.error(MigrationException.requestInvalid("attachmentNames",
                "must_be_a_batch_of_at_most_" + MAX_BATCH_SIZE));
        }
        return selectionService.resolve(
                request.getSourcePolicyName(),
                request.getTargetPolicyName(),
                request.getAttachmentNames())
            .flatMap(selection -> {
                var checkedAt = Times.now();
                var itemsMono = Flux.fromIterable(selection.attachments())
                    .map(attachment -> buildItem(attachment, selection))
                    .collectList();
                var warningsMono = Flux.fromIterable(selection.attachments())
                    .flatMapSequential(this::sourceWarning, PROBE_CONCURRENCY)
                    .filter(Optional::isPresent)
                    .map(Optional::get)
                    .collectList();
                return Mono.zip(itemsMono, warningsMono)
                    .map(tuple -> {
                        var items = tuple.getT1();
                        var warnings = tuple.getT2();
                        int compatible = (int) items.stream()
                            .filter(item -> item.getResult() == PrecheckResult.COMPATIBLE)
                            .count();
                        int incompatible = items.size() - compatible;
                        return new PrecheckResponse(
                            selection.sourcePolicyName(),
                            selection.targetPolicyName(),
                            Times.format(checkedAt),
                            selection.targetPolicy().summary(),
                            items,
                            warnings,
                            new PrecheckSummary(compatible, incompatible));
                    });
            })
            .timeout(PRECHECK_TIMEOUT);
    }

    private PrecheckItem buildItem(Attachment attachment,
        MigrationSelectionService.Selection selection) {
        var reasons = compatibilityService.check(attachment, selection.targetPolicy());
        var result = reasons.isEmpty()
            ? PrecheckResult.COMPATIBLE : PrecheckResult.INCOMPATIBLE;
        var spec = attachment.getSpec();
        var name = attachment.getMetadata() == null
            ? null : attachment.getMetadata().getName();
        var displayName = spec == null ? null : spec.getDisplayName();
        return new PrecheckItem(name, displayName, result, new ArrayList<>(reasons));
    }

    private Mono<Optional<SourceWarning>> sourceWarning(Attachment attachment) {
        var name = attachment.getMetadata() == null
            ? null : attachment.getMetadata().getName();
        return urlService.resolveAbsoluteSourceUrl(attachment)
            .flatMap(maybeUrl -> {
                if (maybeUrl.isEmpty()) {
                    return Mono.just(Optional.of(new SourceWarning(
                        name, SOURCE_UNRESOLVED,
                        "旧附件相对路径无法解析为站点绝对外部地址，转存可能失败")));
                }
                return safeHttpClient.probe(maybeUrl.get(), SOURCE_PROBE_TIMEOUT)
                    .map(probe -> {
                        if (probe.reachable()) {
                            return Optional.<SourceWarning>empty();
                        }
                        return Optional.of(new SourceWarning(
                            name, SOURCE_UNREACHABLE,
                            "旧附件公开链接不可达，转存可能失败"));
                    });
            })
            .defaultIfEmpty(Optional.of(new SourceWarning(
                name, SOURCE_UNRESOLVED,
                "旧附件相对路径无法解析为站点绝对外部地址，转存可能失败")));
    }

}
