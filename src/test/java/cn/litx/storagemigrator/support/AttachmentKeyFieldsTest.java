package cn.litx.storagemigrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import cn.litx.storagemigrator.model.AttachmentKeyFields;
import cn.litx.storagemigrator.model.SourceCheckStatus;
import cn.litx.storagemigrator.model.SourceSnapshot;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Metadata;

class AttachmentKeyFieldsTest {

    private static final Instant NOW = Instant.parse("2026-12-25T10:30:00Z");

    @Test
    void capturesWhitelistedFieldsOnly() {
        var attachment = attachment("default-policy");
        attachment.getMetadata().setAnnotations(Map.of("secret", "value"));
        var fields = AttachmentKeyFields.of(attachment);

        assertThat(fields.policyName()).isEqualTo("default-policy");
        assertThat(fields.displayName()).isEqualTo("cover.png");
        assertThat(fields.groupName()).isEqualTo("default");
        assertThat(fields.ownerName()).isEqualTo("admin");
        assertThat(fields.mediaType()).isEqualTo("image/png");
        assertThat(fields.size()).isEqualTo(102400L);
        assertThat(fields.tags()).containsExactlyInAnyOrder("blog", "hero");
        assertThat(fields.permalink()).isEqualTo("/upload/cover.png");
        assertThat(fields.thumbnails()).containsEntry("L", "/upload/thumbnails/cover.png");

        var snapshot = fields.toSourceSnapshot();
        assertThat(snapshot.getDisplayName()).isEqualTo("cover.png");
        assertThat(snapshot.getPermalink()).isEqualTo("/upload/cover.png");
        assertThat(snapshot.getThumbnails()).containsEntry("L", "/upload/thumbnails/cover.png");
    }

    @Test
    void noChangesReportedForIdenticalAttachment() {
        var attachment = attachment("default-policy");
        var expected = AttachmentKeyFields.of(attachment);
        assertThat(AttachmentKeyFields.of(attachment).changedFieldsComparedTo(expected)).isEmpty();
    }

    @Test
    void reportsChangedFieldsInContractOrder() {
        var expected = AttachmentKeyFields.of(attachment("default-policy"));

        var changed = attachment("s3-policy");
        changed.getSpec().setDisplayName("other.png");
        changed.getStatus().setPermalink("/upload/other.png");
        changed.getStatus().setThumbnails(Map.of("L", "/upload/thumbnails/other.png"));
        changed.getSpec().setMediaType("image/gif");
        changed.getSpec().setSize(1L);

        assertThat(AttachmentKeyFields.of(changed).changedFieldsComparedTo(expected))
            .containsExactly("policyName", "displayName", "permalink", "thumbnails", "mediaType", "size");
    }

    @Test
    void nullAndEmptyThumbnailsAreEquivalent() {
        var emptyAttachment = attachment("default-policy");
        emptyAttachment.getStatus().setThumbnails(Map.of());
        var expected = AttachmentKeyFields.of(emptyAttachment);
        var withEmpty = attachment("default-policy");
        withEmpty.getStatus().setThumbnails(Map.of());
        assertThat(AttachmentKeyFields.of(withEmpty).changedFieldsComparedTo(expected)).isEmpty();

        var withNull = attachment("default-policy");
        withNull.getStatus().setThumbnails(null);
        assertThat(AttachmentKeyFields.of(withNull).changedFieldsComparedTo(expected)).isEmpty();
    }

    @Test
    void checkSourceReportsMissingForAbsentOrTerminatingAttachment() {
        var snapshot = AttachmentAccessor.toSourceSnapshot(attachment("default-policy"));
        var absent = AttachmentAccessor.checkSource(snapshot, "default-policy", null, NOW);
        assertThat(absent.getStatus()).isEqualTo(SourceCheckStatus.MISSING);
        assertThat(absent.getChangedFields()).isEmpty();

        var terminating = attachment("default-policy");
        terminating.getMetadata().setDeletionTimestamp(NOW);
        var missing = AttachmentAccessor.checkSource(snapshot, "default-policy", terminating, NOW);
        assertThat(missing.getStatus()).isEqualTo(SourceCheckStatus.MISSING);
    }

    @Test
    void checkSourceReportsOkOrChanged() {
        var snapshot = AttachmentAccessor.toSourceSnapshot(attachment("default-policy"));
        var same = AttachmentAccessor.checkSource(snapshot, "default-policy", attachment("default-policy"), NOW);
        assertThat(same.getStatus()).isEqualTo(SourceCheckStatus.OK);
        assertThat(same.getCheckedAt()).isEqualTo(NOW);

        var changedAttachment = attachment("default-policy");
        changedAttachment.getSpec().setSize(5L);
        var changed = AttachmentAccessor.checkSource(snapshot, "default-policy", changedAttachment, NOW);
        assertThat(changed.getStatus()).isEqualTo(SourceCheckStatus.CHANGED);
        assertThat(changed.getChangedFields()).containsExactly("size");
    }

    @Test
    void snapshotWithoutPolicyIsComparedAgainstExpectedPolicyName() {
        var snapshot = new SourceSnapshot("cover.png", "default", "admin", "image/png", 102400L,
            java.util.List.of("blog", "hero"), "/upload/cover.png",
            Map.of("L", "/upload/thumbnails/cover.png"));
        var check = AttachmentAccessor.checkSource(snapshot, "default-policy", attachment("default-policy"), NOW);
        assertThat(check.getStatus()).isEqualTo(SourceCheckStatus.OK);
        var policyChanged = AttachmentAccessor.checkSource(snapshot, "other-policy", attachment("default-policy"), NOW);
        assertThat(policyChanged.getStatus()).isEqualTo(SourceCheckStatus.CHANGED);
        assertThat(policyChanged.getChangedFields()).containsExactly("policyName");
    }

    private static Attachment attachment(String policyName) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName("att-1");
        attachment.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setDisplayName("cover.png");
        spec.setGroupName("default");
        spec.setOwnerName("admin");
        spec.setPolicyName(policyName);
        spec.setMediaType("image/png");
        spec.setSize(102400L);
        spec.setTags(Set.of("blog", "hero"));
        attachment.setSpec(spec);
        var status = new Attachment.AttachmentStatus();
        status.setPermalink("/upload/cover.png");
        var thumbnails = new LinkedHashMap<String, String>();
        thumbnails.put("L", "/upload/thumbnails/cover.png");
        status.setThumbnails(thumbnails);
        attachment.setStatus(status);
        return attachment;
    }
}
