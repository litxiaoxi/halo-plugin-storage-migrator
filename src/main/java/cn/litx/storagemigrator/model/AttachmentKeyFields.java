package cn.litx.storagemigrator.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import run.halo.app.core.extension.attachment.Attachment;

/**
 * Key fields of an attachment used for the source snapshot and change
 * detection. Only whitelisted fields are captured; annotations are never
 * copied (except location annotations handled separately by the shared object
 * matcher).
 */
public record AttachmentKeyFields(
    String policyName,
    String displayName,
    String groupName,
    String ownerName,
    String mediaType,
    Long size,
    List<String> tags,
    String permalink,
    Map<String, String> thumbnails) {

    public static AttachmentKeyFields of(Attachment attachment) {
        if (attachment == null) {
            return new AttachmentKeyFields(null, null, null, null, null, null, List.of(), null, Map.of());
        }
        var spec = attachment.getSpec();
        var status = attachment.getStatus();
        var tags = spec == null || spec.getTags() == null
            ? List.<String>of()
            : List.copyOf(spec.getTags());
        var thumbnails = status == null || status.getThumbnails() == null
            ? Map.<String, String>of()
            : new LinkedHashMap<>(status.getThumbnails());
        return new AttachmentKeyFields(
            spec == null ? null : spec.getPolicyName(),
            spec == null ? null : spec.getDisplayName(),
            spec == null ? null : spec.getGroupName(),
            spec == null ? null : spec.getOwnerName(),
            spec == null ? null : spec.getMediaType(),
            spec == null ? null : spec.getSize(),
            tags,
            status == null ? null : status.getPermalink(),
            thumbnails);
    }

    public static AttachmentKeyFields fromSnapshot(SourceSnapshot snapshot, String policyName) {
        if (snapshot == null) {
            return new AttachmentKeyFields(policyName, null, null, null, null, null, List.of(), null, Map.of());
        }
        return new AttachmentKeyFields(
            policyName,
            snapshot.getDisplayName(),
            snapshot.getGroupName(),
            snapshot.getOwnerName(),
            snapshot.getMediaType(),
            snapshot.getSize(),
            snapshot.getTags() == null ? List.of() : List.copyOf(snapshot.getTags()),
            snapshot.getPermalink(),
            normalizeThumbnails(snapshot.getThumbnails()));
    }

    public SourceSnapshot toSourceSnapshot() {
        return new SourceSnapshot(
            displayName,
            groupName,
            ownerName,
            mediaType,
            size,
            tags == null ? List.of() : List.copyOf(tags),
            permalink,
            normalizeThumbnails(thumbnails));
    }

    /**
     * Returns the changed key field names in contract order:
     * {@code policyName, displayName, permalink, thumbnails, mediaType, size}.
     * Tags and owner/group are part of the snapshot but not change-checked.
     */
    public List<String> changedFieldsComparedTo(AttachmentKeyFields expected) {
        var changed = new ArrayList<String>();
        if (expected == null) {
            return changed;
        }
        if (!Objects.equals(policyName, expected.policyName)) {
            changed.add("policyName");
        }
        if (!Objects.equals(displayName, expected.displayName)) {
            changed.add("displayName");
        }
        if (!Objects.equals(permalink, expected.permalink)) {
            changed.add("permalink");
        }
        if (!normalizeThumbnails(thumbnails).equals(normalizeThumbnails(expected.thumbnails))) {
            changed.add("thumbnails");
        }
        if (!Objects.equals(mediaType, expected.mediaType)) {
            changed.add("mediaType");
        }
        if (!Objects.equals(size, expected.size)) {
            changed.add("size");
        }
        return changed;
    }

    private static Map<String, String> normalizeThumbnails(Map<String, String> value) {
        if (value == null || value.isEmpty()) {
            return Map.of();
        }
        return new LinkedHashMap<>(value);
    }
}
