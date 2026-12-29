package cn.litx.storagemigrator.support;

import cn.litx.storagemigrator.MigrationConstants;
import cn.litx.storagemigrator.model.AttachmentKeyFields;
import cn.litx.storagemigrator.model.SourceCheck;
import cn.litx.storagemigrator.model.SourceCheckStatus;
import cn.litx.storagemigrator.model.SourceSnapshot;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Queries;

/**
 * Attachment access helper: lists attachments by policy, filters terminating
 * records, captures key field snapshots and compares them with expectations.
 */
@Component
@RequiredArgsConstructor
public class AttachmentAccessor {

    private static final Sort BY_NAME = Sort.by(Sort.Order.asc("metadata.name"));

    private final ReactiveExtensionClient client;

    /** Lists all attachments of the policy (including terminating records). */
    public Flux<Attachment> listByPolicy(String policyName) {
        if (Texts.isBlank(policyName)) {
            return Flux.empty();
        }
        var options = ListOptions.builder()
            .fieldQuery(Queries.equal("spec.policyName", policyName))
            .build();
        return client.listAll(Attachment.class, options, BY_NAME)
            .filter(attachment -> attachment.getSpec() != null
                && policyName.equals(attachment.getSpec().getPolicyName()));
    }

    /** Lists attachments of the policy that are not being deleted. */
    public Flux<Attachment> listActiveByPolicy(String policyName) {
        return listByPolicy(policyName).filter(attachment -> !isTerminating(attachment));
    }

    /**
     * Lists attachments of the policy annotated with
     * {@code migration-job = jobName} (created by or for the given job,
     * including crash residues).
     */
    public Flux<Attachment> listForJob(String policyName, String jobName) {
        if (Texts.isBlank(jobName)) {
            return Flux.empty();
        }
        return listByPolicy(policyName)
            .filter(attachment -> attachment.getMetadata() != null
                && attachment.getMetadata().getAnnotations() != null
                && jobName.equals(attachment.getMetadata().getAnnotations()
                    .get(MigrationConstants.ANNOTATION_MIGRATION_JOB)));
    }

    /** Returns the attachment metadata.name or null. */
    public static String nameOf(Attachment attachment) {
        return attachment == null || attachment.getMetadata() == null
            ? null : attachment.getMetadata().getName();
    }

    /** Fetches an attachment by name; empty when it does not exist. */
    public Mono<Attachment> fetch(String name) {
        if (Texts.isBlank(name)) {
            return Mono.empty();
        }
        return client.fetch(Attachment.class, name);
    }

    /** Fetches an attachment as an optional value. */
    public Mono<Optional<Attachment>> find(String name) {
        return fetch(name).map(Optional::of).defaultIfEmpty(Optional.empty());
    }

    public static boolean isTerminating(Attachment attachment) {
        return attachment != null
            && attachment.getMetadata() != null
            && attachment.getMetadata().getDeletionTimestamp() != null;
    }

    public static SourceSnapshot toSourceSnapshot(Attachment attachment) {
        return AttachmentKeyFields.of(attachment).toSourceSnapshot();
    }

    /**
     * Compares the current attachment with the expected snapshot and policy.
     * A missing (or terminating) attachment yields {@code MISSING}.
     */
    public static SourceCheck checkSource(SourceSnapshot snapshot, String expectedPolicyName,
        Attachment current, Instant checkedAt) {
        if (current == null || isTerminating(current)) {
            return new SourceCheck(checkedAt, SourceCheckStatus.MISSING, List.of());
        }
        var expected = AttachmentKeyFields.fromSnapshot(snapshot, expectedPolicyName);
        var changed = AttachmentKeyFields.of(current).changedFieldsComparedTo(expected);
        if (changed.isEmpty()) {
            return new SourceCheck(checkedAt, SourceCheckStatus.OK, List.of());
        }
        return new SourceCheck(checkedAt, SourceCheckStatus.CHANGED, changed);
    }
}
