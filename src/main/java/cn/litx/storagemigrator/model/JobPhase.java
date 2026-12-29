package cn.litx.storagemigrator.model;

/**
 * Lifecycle phase of a migration job. Values match the API contract exactly.
 */
public enum JobPhase {
    RUNNING,
    PAUSED,
    PARTIALLY_FAILED,
    CANCELLING,
    CANCEL_CLEANING,
    AWAITING_REWRITE_DECISION,
    REWRITING,
    AWAITING_CONFIRM,
    CLEANING,
    COMPLETED,
    ROLLING_BACK,
    ROLLBACK_AWAITING_CONFLICT,
    ROLLBACK_AWAITING_CHOICE,
    ROLLBACK_CLEANING,
    ROLLED_BACK,
    CANCELLED,
    ABORTED;

    public boolean isTerminal() {
        return this == COMPLETED
            || this == ROLLED_BACK
            || this == CANCELLED
            || this == ABORTED;
    }
}
