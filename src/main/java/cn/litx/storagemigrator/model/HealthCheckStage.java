package cn.litx.storagemigrator.model;

/**
 * Stages reported by the confirmation health check progress endpoint. The
 * health check runs inside the HTTP request; progress is kept in memory so the
 * console can render live feedback without writing extensions for every tick.
 */
public enum HealthCheckStage {

    PREPARING("准备校验"),
    CHECKING_NEW_ATTACHMENTS("校验新附件记录与链接"),
    SCANNING_REFERENCES("扫描残留旧链接引用"),
    CHECKING_OLD_ATTACHMENTS("检查旧附件状态"),
    BUILDING_CLEANUP_PREVIEW("估算旧附件清理范围"),
    SAVING_RESULTS("保存校验结果"),
    COMPLETED("校验完成"),
    FAILED("校验失败");

    private final String label;

    HealthCheckStage(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }
}
