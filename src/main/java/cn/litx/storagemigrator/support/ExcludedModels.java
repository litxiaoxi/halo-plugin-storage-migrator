package cn.litx.storagemigrator.support;

import cn.litx.storagemigrator.MigrationConstants;
import java.util.Map;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Extension;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.Secret;
import run.halo.app.extension.Unstructured;

/**
 * Determines which models and records are excluded from scanning, rewriting
 * and reference statistics:
 * <ul>
 *   <li>{@code Attachment} ({@code storage.halo.run/v1alpha1});</li>
 *   <li>{@code Secret} ({@code group="", version=v1alpha1});</li>
 *   <li>all extensions of the plugin's own group {@code storage-migrator.litx.cn};</li>
 *   <li>the plugin setting ConfigMap {@code storage-migrator-config}.</li>
 * </ul>
 */
public final class ExcludedModels {

    public static final GroupVersionKind ATTACHMENT_GVK =
        new GroupVersionKind("storage.halo.run", "v1alpha1", Attachment.KIND);

    public static final GroupVersionKind SECRET_GVK =
        new GroupVersionKind("", "v1alpha1", Secret.KIND);

    public static final GroupVersionKind CONFIG_MAP_GVK =
        new GroupVersionKind("", "v1alpha1", ConfigMap.KIND);

    public static final GroupVersionKind SETTINGS_CONFIG_MAP_GVK =
        new GroupVersionKind("", "v1alpha1", ConfigMap.KIND);

    private ExcludedModels() {
    }

    /** True when the whole model must be excluded from scans. */
    public static boolean isExcludedModel(Scheme scheme) {
        return scheme != null && isExcludedGvk(scheme.groupVersionKind());
    }

    /** True when every record of the model must be excluded. */
    public static boolean isExcludedGvk(GroupVersionKind gvk) {
        if (gvk == null) {
            return false;
        }
        if (MigrationConstants.API_GROUP.equals(gvk.group())) {
            return true;
        }
        return ATTACHMENT_GVK.equals(gvk) || SECRET_GVK.equals(gvk);
    }

    /** True when the specific record must be excluded. */
    public static boolean isExcludedGvk(GroupVersionKind gvk, String name) {
        if (isExcludedGvk(gvk)) {
            return true;
        }
        return SETTINGS_CONFIG_MAP_GVK.equals(gvk)
            && MigrationConstants.CONFIG_MAP_NAME.equals(name);
    }

    /** True when the unstructured record must be excluded. */
    public static boolean isExcluded(Unstructured record) {
        if (record == null) {
            return false;
        }
        return isExcluded(record.getApiVersion(), record.getKind(), metadataName(record.getData()));
    }

    /** True when the typed extension must be excluded. */
    public static boolean isExcluded(Extension extension) {
        if (extension == null) {
            return false;
        }
        var apiVersion = extension.getApiVersion();
        var kind = extension.getKind();
        String name = extension.getMetadata() == null ? null : extension.getMetadata().getName();
        return isExcluded(apiVersion, kind, name);
    }

    public static boolean isExcluded(String apiVersion, String kind, String name) {
        if (Texts.isBlank(apiVersion) || Texts.isBlank(kind)) {
            return false;
        }
        GroupVersionKind gvk;
        try {
            gvk = GroupVersionKind.fromAPIVersionAndKind(apiVersion, kind);
        } catch (Exception ignored) {
            return false;
        }
        return isExcludedGvk(gvk, name);
    }

    private static String metadataName(Map<?, ?> data) {
        if (data == null) {
            return null;
        }
        var metadata = data.get("metadata");
        if (metadata instanceof Map<?, ?> metadataMap) {
            var name = metadataMap.get("name");
            return name instanceof String string ? string : null;
        }
        return null;
    }
}
