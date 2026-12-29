package cn.litx.storagemigrator.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.litx.storagemigrator.model.AttachmentMigrationStatus;
import org.junit.jupiter.api.Test;
import run.halo.app.core.extension.attachment.Attachment;

class AttachmentQueryFilterTest {

    @Test
    void matchesMediaTypeCategories() {
        var image = attachment("image/png", "group-a");
        var video = attachment("video/mp4", "group-a");
        var audio = attachment("audio/mpeg", null);
        var file = attachment("application/pdf", null);
        var unknown = attachment(null, null);

        assertThat(AttachmentQueryService.matchesMediaType(image, "image")).isTrue();
        assertThat(AttachmentQueryService.matchesMediaType(image, "video")).isFalse();
        assertThat(AttachmentQueryService.matchesMediaType(video, "video")).isTrue();
        assertThat(AttachmentQueryService.matchesMediaType(audio, "audio")).isTrue();
        assertThat(AttachmentQueryService.matchesMediaType(file, "file")).isTrue();
        assertThat(AttachmentQueryService.matchesMediaType(unknown, "file")).isTrue();
        assertThat(AttachmentQueryService.matchesMediaType(image, "file")).isFalse();
        assertThat(AttachmentQueryService.matchesMediaType(video, "file")).isFalse();
        assertThat(AttachmentQueryService.matchesMediaType(audio, "file")).isFalse();
        assertThat(AttachmentQueryService.matchesMediaType(image, "image/*")).isTrue();
        assertThat(AttachmentQueryService.matchesMediaType(image, null)).isTrue();
    }

    @Test
    void matchesGroupNameAndUngrouped() {
        var grouped = attachment("image/png", "group-a");
        var ungrouped = attachment("image/png", null);

        assertThat(AttachmentQueryService.matchesGroup(grouped, "group-a")).isTrue();
        assertThat(AttachmentQueryService.matchesGroup(grouped, "group-b")).isFalse();
        assertThat(AttachmentQueryService.matchesGroup(grouped,
            AttachmentQueryService.UNGROUPED_GROUP)).isFalse();
        assertThat(AttachmentQueryService.matchesGroup(ungrouped,
            AttachmentQueryService.UNGROUPED_GROUP)).isTrue();
        assertThat(AttachmentQueryService.matchesGroup(ungrouped, null)).isTrue();
    }

    @Test
    void normalizesAndValidatesStatusFilter() {
        assertThat(AttachmentQueryService.normalizeStatusFilter(null)).isNull();
        assertThat(AttachmentQueryService.normalizeStatusFilter("  ")).isNull();
        assertThat(AttachmentQueryService.normalizeStatusFilter("all")).isNull();
        assertThat(AttachmentQueryService.normalizeStatusFilter("ALL")).isNull();
        assertThat(AttachmentQueryService.normalizeStatusFilter("UNFINISHED"))
            .isEqualTo("unfinished");
        assertThat(AttachmentQueryService.normalizeStatusFilter("migrated"))
            .isEqualTo("migrated");
        assertThat(AttachmentQueryService.normalizeStatusFilter("not_migrated"))
            .isEqualTo("not_migrated");
        assertThat(AttachmentQueryService.normalizeStatusFilter("in_progress"))
            .isEqualTo("in_progress");
        assertThat(AttachmentQueryService.normalizeStatusFilter("failed"))
            .isEqualTo("failed");
        assertThatThrownBy(() -> AttachmentQueryService.normalizeStatusFilter("unknown"))
            .isInstanceOf(MigrationException.class);
    }

    @Test
    void matchesStatusFilters() {
        assertThat(AttachmentQueryService.matchesStatusFilter(
            AttachmentMigrationStatus.NOT_MIGRATED, null)).isTrue();
        assertThat(AttachmentQueryService.matchesStatusFilter(
            AttachmentMigrationStatus.NOT_MIGRATED, "unfinished")).isTrue();
        assertThat(AttachmentQueryService.matchesStatusFilter(
            AttachmentMigrationStatus.IN_PROGRESS, "unfinished")).isTrue();
        assertThat(AttachmentQueryService.matchesStatusFilter(
            AttachmentMigrationStatus.FAILED, "unfinished")).isTrue();
        assertThat(AttachmentQueryService.matchesStatusFilter(
            AttachmentMigrationStatus.MIGRATED, "unfinished")).isFalse();
        assertThat(AttachmentQueryService.matchesStatusFilter(
            AttachmentMigrationStatus.MIGRATED, "migrated")).isTrue();
        assertThat(AttachmentQueryService.matchesStatusFilter(
            AttachmentMigrationStatus.NOT_MIGRATED, "migrated")).isFalse();
        assertThat(AttachmentQueryService.matchesStatusFilter(
            AttachmentMigrationStatus.IN_PROGRESS, "in_progress")).isTrue();
        assertThat(AttachmentQueryService.matchesStatusFilter(
            AttachmentMigrationStatus.FAILED, "failed")).isTrue();
        assertThat(AttachmentQueryService.matchesStatusFilter(
            AttachmentMigrationStatus.NOT_MIGRATED, "not_migrated")).isTrue();
    }

    private static Attachment attachment(String mediaType, String groupName) {
        var attachment = new Attachment();
        var spec = new Attachment.AttachmentSpec();
        spec.setMediaType(mediaType);
        spec.setGroupName(groupName);
        attachment.setSpec(spec);
        return attachment;
    }
}
