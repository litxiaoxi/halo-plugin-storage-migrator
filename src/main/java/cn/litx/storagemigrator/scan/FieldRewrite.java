package cn.litx.storagemigrator.scan;

import java.util.List;

/**
 * One rewritten field intent: JSON Pointer path, replacement count, hit
 * attachments and before/after SHA-256 digests of the field string. Field
 * contents are never retained.
 */
public record FieldRewrite(String path, int replacements, List<String> attachmentNames,
    String beforeHash, String afterHash) {

    public FieldRewrite {
        attachmentNames = attachmentNames == null ? List.of() : List.copyOf(attachmentNames);
    }
}
