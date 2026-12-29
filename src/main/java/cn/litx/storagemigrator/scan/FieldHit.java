package cn.litx.storagemigrator.scan;

import java.util.List;

/**
 * A field hit during record scanning. Only the field path, hit attachments
 * and replacement count are kept; field contents are never retained.
 */
public record FieldHit(String path, List<String> attachmentNames, int replacements) {
}
