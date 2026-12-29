package cn.litx.storagemigrator.support;

import java.util.Map;

/**
 * Halo's User model references avatar attachments by attachment name through
 * metadata annotations. {@code UserReconciler} resolves those names to
 * attachment permalinks and writes them back to {@code spec.avatar} on every
 * User update, so rewriting the avatar URL alone is reverted by the next
 * reconciliation. The attachment names must be migrated together with the URL.
 */
public final class AvatarReferences {

    public static final String ANNOTATION_AVATAR = "halo.run/avatar-attachment-name";
    public static final String ANNOTATION_LAST_AVATAR =
        "halo.run/last-avatar-attachment-name";

    public static final String POINTER_AVATAR =
        "/metadata/annotations/halo.run~1avatar-attachment-name";
    public static final String POINTER_LAST_AVATAR =
        "/metadata/annotations/halo.run~1last-avatar-attachment-name";

    private AvatarReferences() {
    }

    /** True when the record data is a core Halo User extension. */
    public static boolean isUserRecord(Map<?, ?> data) {
        if (data == null) {
            return false;
        }
        return "v1alpha1".equals(data.get("apiVersion")) && "User".equals(data.get("kind"));
    }

    /** True for the annotations whose value is an attachment name. */
    public static boolean isAvatarAnnotation(String key) {
        return ANNOTATION_AVATAR.equals(key) || ANNOTATION_LAST_AVATAR.equals(key);
    }

    /** True for JSON Pointers addressing an avatar attachment-name annotation. */
    public static boolean isAvatarAnnotationPointer(String pointer) {
        return POINTER_AVATAR.equals(pointer) || POINTER_LAST_AVATAR.equals(pointer);
    }
}
