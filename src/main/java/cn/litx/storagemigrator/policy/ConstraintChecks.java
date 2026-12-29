package cn.litx.storagemigrator.policy;

import cn.litx.storagemigrator.model.PolicyConstraints;
import cn.litx.storagemigrator.support.Texts;
import cn.litx.storagemigrator.support.UploadFileNames;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.infra.FileCategoryMatcher;

/**
 * Shared metadata-based constraint checks used by both the local validator
 * and generic inferred validation.
 */
public final class ConstraintChecks {

    private static final String UNKNOWN_MEDIA_TYPE = "application/octet-stream";

    private ConstraintChecks() {
    }

    /** Applies the parsed size, category and extension constraints. */
    public static List<PrecheckReason> check(Attachment attachment, PolicyConstraints constraints) {
        var reasons = new ArrayList<PrecheckReason>();
        if (attachment == null || constraints == null) {
            return reasons;
        }
        var spec = attachment.getSpec();
        var size = spec == null ? null : spec.getSize();
        if (constraints.getMaxFileSize() != null && size != null && size > constraints.getMaxFileSize()) {
            reasons.add(PrecheckReason.of(PrecheckReason.FILE_TOO_LARGE,
                "文件大小 " + formatSize(size) + " 超过目标策略上限 "
                    + formatSize(constraints.getMaxFileSize())));
        }
        var mediaType = resolveMediaType(attachment);
        var categories = constraints.getAllowedFileTypes();
        if (categories != null && !categories.isEmpty() && !matchesAnyCategory(mediaType, categories)) {
            reasons.add(PrecheckReason.of(PrecheckReason.TYPE_NOT_ALLOWED,
                "文件类型 " + mediaType + " 不在目标策略允许的类型范围内"));
        }
        var extensions = constraints.getExtensions();
        if (extensions != null && !extensions.isEmpty()) {
            var extension = extensionOf(attachment).orElse(null);
            if (extension == null || !containsExtension(extensions, extension)) {
                reasons.add(PrecheckReason.of(PrecheckReason.TYPE_NOT_ALLOWED,
                    "文件扩展名 " + (extension == null ? "(无)" : extension)
                        + " 不在目标策略允许的扩展名范围内"));
            }
        }
        return reasons;
    }

    /** Resolves the effective media type from spec or inferred from the file name. */
    public static String resolveMediaType(Attachment attachment) {
        var spec = attachment == null ? null : attachment.getSpec();
        var mediaType = spec == null ? null : spec.getMediaType();
        if (Texts.isNotBlank(mediaType)) {
            return normalizeMediaType(mediaType);
        }
        var displayName = spec == null ? null : spec.getDisplayName();
        return UploadFileNames.inferMediaType(displayName)
            .map(ConstraintChecks::normalizeMediaType)
            .orElse(UNKNOWN_MEDIA_TYPE);
    }

    /** Sanitized upload file name that will be passed to the target handler. */
    public static String uploadFileName(Attachment attachment) {
        var spec = attachment == null ? null : attachment.getSpec();
        var name = attachment == null || attachment.getMetadata() == null
            ? null : attachment.getMetadata().getName();
        return UploadFileNames.sanitize(
            spec == null ? null : spec.getDisplayName(),
            resolveMediaType(attachment),
            name);
    }

    public static Optional<String> extensionOf(Attachment attachment) {
        var displayName = attachment == null || attachment.getSpec() == null
            ? null : attachment.getSpec().getDisplayName();
        return extensionOfName(uploadFileName(attachment)).or(() -> extensionOfName(displayName));
    }

    static Optional<String> extensionOfName(String filename) {
        if (Texts.isBlank(filename)) {
            return Optional.empty();
        }
        var normalized = filename.replace('\\', '/');
        var slash = normalized.lastIndexOf('/');
        var base = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        var dot = base.lastIndexOf('.');
        if (dot <= 0 || dot == base.length() - 1) {
            return Optional.empty();
        }
        return Optional.of(base.substring(dot).toLowerCase(Locale.ROOT));
    }

    private static boolean containsExtension(List<String> allowed, String extension) {
        for (var candidate : allowed) {
            if (candidate == null) {
                continue;
            }
            var normalized = candidate.strip().toLowerCase(Locale.ROOT);
            if (!normalized.startsWith(".")) {
                normalized = "." + normalized;
            }
            if (normalized.equals(extension)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAnyCategory(String mediaType, List<String> categories) {
        for (var category : categories) {
            if (Texts.isBlank(category)) {
                continue;
            }
            try {
                if (FileCategoryMatcher.of(category.strip()).match(mediaType)) {
                    return true;
                }
            } catch (IllegalArgumentException ignored) {
                // Unknown category names are ignored; runtime failures fall back
                // to the partial failure flow.
            }
        }
        return false;
    }

    private static String normalizeMediaType(String mediaType) {
        var normalized = mediaType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        return normalized.isEmpty() ? UNKNOWN_MEDIA_TYPE : normalized;
    }

    /** Human-readable byte size using binary units, e.g. {@code 20 MB}. */
    public static String formatSize(long bytes) {
        long absolute = Math.max(0, bytes);
        long kb = 1024L;
        long mb = kb * 1024L;
        long gb = mb * 1024L;
        if (absolute >= gb) {
            return trimNumber((double) absolute / gb) + " GB";
        }
        if (absolute >= mb) {
            return trimNumber((double) absolute / mb) + " MB";
        }
        if (absolute >= kb) {
            return trimNumber((double) absolute / kb) + " KB";
        }
        return absolute + " B";
    }

    private static String trimNumber(double value) {
        var text = String.format(Locale.ROOT, "%.1f", value);
        return text.endsWith(".0") ? text.substring(0, text.length() - 2) : text;
    }
}
