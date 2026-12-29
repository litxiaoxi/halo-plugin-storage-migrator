package cn.litx.storagemigrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.Unstructured;

class ExcludedModelsTest {

    @Test
    void excludesAttachmentAndSecretModels() {
        assertThat(ExcludedModels.isExcludedGvk(
            new GroupVersionKind("storage.halo.run", "v1alpha1", "Attachment"))).isTrue();
        assertThat(ExcludedModels.isExcludedModel(null)).isFalse();
        assertThat(ExcludedModels.isExcludedGvk(new GroupVersionKind("", "v1alpha1", "Secret"))).isTrue();
    }

    @Test
    void excludesAllPluginOwnedExtensions() {
        assertThat(ExcludedModels.isExcludedGvk(
            new GroupVersionKind("storage-migrator.litx.cn", "v1alpha1", "MigrationJob"))).isTrue();
        assertThat(ExcludedModels.isExcludedGvk(
            new GroupVersionKind("storage-migrator.litx.cn", "v1alpha1", "AttachmentMigrationState"))).isTrue();
        assertThat(ExcludedModels.isExcluded("storage-migrator.litx.cn/v1alpha1", "MigrationLock", "migration-lock"))
            .isTrue();
    }

    @Test
    void excludesOnlyPluginSettingConfigMap() {
        var gvk = new GroupVersionKind("", "v1alpha1", "ConfigMap");
        assertThat(ExcludedModels.isExcludedGvk(gvk, "storage-migrator-config")).isTrue();
        assertThat(ExcludedModels.isExcludedGvk(gvk, "theme-earth-config")).isFalse();
        assertThat(ExcludedModels.isExcluded("v1alpha1", "ConfigMap", "storage-migrator-config")).isTrue();
        assertThat(ExcludedModels.isExcluded("v1alpha1", "ConfigMap", "other-config")).isFalse();
    }

    @Test
    void doesNotExcludeRegularOrThirdPartyModels() {
        assertThat(ExcludedModels.isExcluded("content.halo.run/v1alpha1", "Post", "post-1")).isFalse();
        assertThat(ExcludedModels.isExcluded("content.halo.run/v1alpha1", "Snapshot", "snap-1")).isFalse();
        assertThat(ExcludedModels.isExcluded("third-party.example.com/v1alpha1", "Widget", "widget-1")).isFalse();
        assertThat(ExcludedModels.isExcludedGvk(new GroupVersionKind("content.halo.run", "v1alpha1", "Comment")))
            .isFalse();
    }

    @Test
    void excludesUnstructuredRecords() {
        var configData = new HashMap<String, Object>();
        configData.put("apiVersion", "v1alpha1");
        configData.put("kind", "ConfigMap");
        configData.put("metadata", Map.of("name", "storage-migrator-config"));
        assertThat(ExcludedModels.isExcluded(new Unstructured(configData))).isTrue();

        var postData = new HashMap<String, Object>();
        postData.put("apiVersion", "content.halo.run/v1alpha1");
        postData.put("kind", "Post");
        postData.put("metadata", Map.of("name", "post-1"));
        assertThat(ExcludedModels.isExcluded(new Unstructured(postData))).isFalse();

        var attachmentData = new HashMap<String, Object>();
        attachmentData.put("apiVersion", "storage.halo.run/v1alpha1");
        attachmentData.put("kind", "Attachment");
        attachmentData.put("metadata", Map.of("name", "att-1"));
        assertThat(ExcludedModels.isExcluded(new Unstructured(attachmentData))).isTrue();
    }

    @Test
    void schemeExclusionUsesGroupVersionKind() {
        var scheme = Scheme.buildFromType(cn.litx.storagemigrator.extension.MigrationJob.class);
        assertThat(ExcludedModels.isExcludedModel(scheme)).isTrue();
    }
}
