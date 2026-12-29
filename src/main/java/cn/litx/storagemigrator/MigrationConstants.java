package cn.litx.storagemigrator;

/**
 * Shared constants of the storage-migrator plugin.
 */
public final class MigrationConstants {

    /** API group used by all plugin-owned extensions. */
    public static final String API_GROUP = "storage-migrator.litx.cn";

    /** API version used by all plugin-owned extensions. */
    public static final String API_VERSION = "v1alpha1";

    public static final String PLUGIN_NAME = "storage-migrator";

    public static final String SETTINGS_NAME = "storage-migrator-settings";

    /** Plugin setting ConfigMap; excluded from scanning and rewriting. */
    public static final String CONFIG_MAP_NAME = "storage-migrator-config";

    /** Fixed metadata.name of the global singleton lock. */
    public static final String LOCK_NAME = "migration-lock";

    public static final String ANNOTATION_PREFIX = API_GROUP + "/";

    public static final String ANNOTATION_MIGRATED_FROM = ANNOTATION_PREFIX + "migrated-from";

    public static final String ANNOTATION_LINEAGE = ANNOTATION_PREFIX + "lineage";

    public static final String ANNOTATION_MIGRATION_JOB = ANNOTATION_PREFIX + "migration-job";

    /** Finalizer managed by Halo's AttachmentReconciler. */
    public static final String FINALIZER_ATTACHMENT_MANAGER = "attachment-manager";

    private MigrationConstants() {
    }
}
