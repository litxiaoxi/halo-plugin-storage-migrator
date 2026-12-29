package cn.litx.storagemigrator.job;

import java.util.Set;

/**
 * Classifies framework/store exceptions by simple class name so the plugin
 * only relies on the Halo {@code api} module (store-specific exception types
 * live in the application module).
 */
public final class ErrorClassification {

    private static final Set<String> OPTIMISTIC_CONFLICT_NAMES = Set.of(
        "OptimisticLockingFailureException",
        "ObjectOptimisticLockingFailureException",
        "OptimisticLockException",
        "StaleObjectStateException",
        "StaleStateException");

    private static final Set<String> DUPLICATE_NAMES = Set.of(
        "DuplicateNameException",
        "DuplicateKeyException",
        "DataIntegrityViolationException");

    private static final Set<String> NOT_FOUND_NAMES = Set.of(
        "ExtensionNotFoundException",
        "NotFoundException");

    private ErrorClassification() {
    }

    /** True when the error indicates an optimistic version conflict. */
    public static boolean isOptimisticConflict(Throwable error) {
        return anyClassName(error, OPTIMISTIC_CONFLICT_NAMES);
    }

    /** True when the error indicates a duplicate extension name. */
    public static boolean isDuplicate(Throwable error) {
        return anyClassName(error, DUPLICATE_NAMES);
    }

    /** True when the error indicates a missing extension record. */
    public static boolean isNotFound(Throwable error) {
        return anyClassName(error, NOT_FOUND_NAMES);
    }

    /** Safe short description: only simple class names, never messages. */
    public static String safeReason(Throwable error) {
        if (error == null) {
            return "unknown";
        }
        var current = error;
        int depth = 0;
        while (current != null && depth < 16) {
            var name = current.getClass().getSimpleName();
            if (!name.isEmpty() && !"RuntimeException".equals(name)
                && !"Exception".equals(name) && !"Throwable".equals(name)) {
                return name;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
            depth++;
        }
        var fallback = error.getClass().getSimpleName();
        return fallback.isEmpty() ? "unknown" : fallback;
    }

    private static boolean anyClassName(Throwable error, Set<String> names) {
        var current = error;
        int depth = 0;
        while (current != null && depth < 16) {
            if (names.contains(current.getClass().getSimpleName())) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
            depth++;
        }
        return false;
    }
}
