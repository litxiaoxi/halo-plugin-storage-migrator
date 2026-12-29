import { describe, expect, it } from "vitest";
import { jobDetail, progressSnapshot } from "@/test/factories";
import { buildJobStatus, buildJobSteps, type JobStepView } from "../jobStatus";

function step(steps: JobStepView[], key: string): JobStepView {
  const found = steps.find((item) => item.key === key);
  if (!found) {
    throw new Error(`missing step: ${key}`);
  }
  return found;
}

describe("buildJobSteps", () => {
  it("marks transfer and confirm progress for awaiting confirmation", () => {
    const steps = buildJobSteps(
      jobDetail("job-1", {
        phase: "AWAITING_CONFIRM",
        rewriteReferences: true,
      })
    );
    expect(step(steps, "transfer").state).toBe("done");
    expect(step(steps, "decide").state).toBe("done");
    expect(step(steps, "decide").note).toBe("已选择改写");
    expect(step(steps, "rewrite").state).toBe("done");
    expect(step(steps, "confirm").state).toBe("action");
    expect(step(steps, "cleanup").state).toBe("todo");
    expect(step(steps, "done").state).toBe("todo");
  });

  it("skips the rewrite step when the operator chose not to rewrite", () => {
    const steps = buildJobSteps(
      jobDetail("job-1", {
        phase: "AWAITING_CONFIRM",
        rewriteReferences: false,
      })
    );
    expect(step(steps, "decide").state).toBe("done");
    expect(step(steps, "decide").note).toBe("不改写");
    expect(step(steps, "rewrite").state).toBe("skipped");
    expect(step(steps, "rewrite").note).toBe("未改写");
  });

  it("shows the rewriting step as active while rewriting", () => {
    const steps = buildJobSteps(
      jobDetail("job-1", {
        phase: "REWRITING",
        rewriteReferences: true,
        rewriteItemCount: 5,
        rewrittenCount: 2,
      })
    );
    expect(step(steps, "rewrite").state).toBe("active");
    expect(step(steps, "rewrite").note).toBe("已改写 2 / 5");
  });

  it("uses rollback steps for rollback phases", () => {
    const steps = buildJobSteps(
      jobDetail("job-1", {
        phase: "ROLLBACK_AWAITING_CONFLICT",
        rewriteReferences: true,
        rollbackConflictCount: 3,
      })
    );
    expect(step(steps, "transfer").state).toBe("done");
    expect(step(steps, "rollback").state).toBe("done");
    expect(step(steps, "conflicts").state).toBe("waiting");
    expect(step(steps, "conflicts").note).toBe("3 条待处置");
    expect(step(steps, "disposition").state).toBe("todo");
    expect(step(steps, "rolledBack").state).toBe("todo");
  });

  it("marks the terminal step for cancelled and aborted jobs", () => {
    const cancelled = buildJobSteps(
      jobDetail("job-1", {
        phase: "CANCELLED",
        transferredCount: 2,
        newAttachmentDisposition: "KEEP_NEW",
      })
    );
    expect(step(cancelled, "transfer").state).toBe("muted");
    expect(step(cancelled, "cleanup").note).toBe("保留已转存附件");
    expect(step(cancelled, "done").title).toBe("已取消");
    expect(step(cancelled, "done").state).toBe("done");

    const aborted = buildJobSteps(
      jobDetail("job-2", {
        phase: "ABORTED",
        abortedFromPhase: "AWAITING_CONFIRM",
      })
    );
    expect(step(aborted, "confirm").state).toBe("danger");
    expect(step(aborted, "done").title).toBe("已强制终止");
    expect(step(aborted, "done").state).toBe("danger");
  });
});

describe("buildJobStatus", () => {
  it("highlights the confirmation action after rewriting completes", () => {
    const status = buildJobStatus(
      jobDetail("job-1", {
        phase: "AWAITING_CONFIRM",
        rewriteReferences: true,
        attachmentCount: 2,
        transferredCount: 2,
        rewrittenCount: 3,
      }),
      null
    );
    expect(status.tone).toBe("action");
    expect(status.eyebrow).toBe("需要你操作");
    expect(status.title).toBe("链接改写已完成，等待你确认");
    expect(status.description).toContain("检查图片");
    expect(status.action).toEqual({ kind: "confirm", label: "确认无误" });
    expect(status.stats.some((stat) => stat.label === "已改写记录" && stat.value === "3")).toBe(
      true
    );
    expect(status.stats.some((stat) => stat.label === "旧附件处置" && stat.value === "尚未选择")).toBe(
      true
    );
  });

  it("blocks confirmation and points at conflicts when rollback conflicts exist", () => {
    const status = buildJobStatus(
      jobDetail("job-1", {
        phase: "AWAITING_CONFIRM",
        rewriteReferences: true,
        rollbackConflictCount: 2,
      }),
      null
    );
    expect(status.title).toContain("回滚冲突");
    expect(status.action?.kind).toBe("view-conflicts");
    expect(status.action?.label).toContain("2");
  });

  it("shows live transfer speed and ETA while running", () => {
    const status = buildJobStatus(
      jobDetail("job-1", {
        phase: "RUNNING",
        attachmentCount: 4,
        transferredCount: 2,
        totalBytes: 409600,
        transferredBytes: 204800,
      }),
      progressSnapshot()
    );
    expect(status.tone).toBe("running");
    expect(status.spinning).toBe(true);
    expect(status.title).toBe("正在转存附件");
    expect(status.description).toContain("当前速度 2.00 MB/s");
    expect(status.description).toContain("预计剩余 25 秒");
    expect(status.progress?.percent).toBe(50);
  });

  it("reflects failures and fallback progress in the hero progress fill", () => {
    const failed = buildJobStatus(
      jobDetail("job-1", { phase: "RUNNING", attachmentCount: 4 }),
      progressSnapshot({
        items: {
          total: 4,
          completed: 2,
          succeeded: 0,
          failed: 2,
          abandoned: 0,
          inProgress: 1,
        },
      })
    );
    expect(failed.progress?.fill).toBe("danger");

    const fallback = buildJobStatus(
      jobDetail("job-1", { phase: "RUNNING", attachmentCount: 4 }),
      null
    );
    expect(fallback.progress?.fill).toBe("muted");

    const paused = buildJobStatus(
      jobDetail("job-1", { phase: "PAUSED" }),
      progressSnapshot({ paused: true })
    );
    expect(paused.progress?.fill).toBe("warning");
  });

  it("hands failed rewrite items back to the operator instead of spinning", () => {
    const status = buildJobStatus(
      jobDetail("job-1", {
        phase: "REWRITING",
        rewriteReferences: true,
        rewriteItemCount: 5,
        rewrittenCount: 2,
        failedRewriteItemCount: 1,
      }),
      null
    );
    expect(status.tone).toBe("waiting");
    expect(status.spinning).toBeFalsy();
    expect(status.eyebrow).toBe("需要你操作");
    expect(status.title).toContain("1 条改写项失败");
    expect(status.action?.kind).toBe("view-failed-rewrites");
    expect(status.progress?.fill).toBe("warning");
  });

  it("surfaces a preparation scan failure without an active spinner", () => {
    const status = buildJobStatus(
      jobDetail("job-1", {
        phase: "REWRITING",
        rewriteReferences: true,
        error: { code: "SCAN_FAILED", message: "改写前扫描失败: content.halo.run/v1alpha1/Post" },
      }),
      null
    );
    expect(status.tone).toBe("danger");
    expect(status.spinning).toBeFalsy();
    expect(status.title).toContain("扫描失败");
    expect(status.description).toContain("改写前扫描失败");
    expect(status.action).toBeUndefined();
  });

  it("asks for an explicit rewrite decision after transfer completes", () => {
    const status = buildJobStatus(
      jobDetail("job-1", {
        phase: "AWAITING_REWRITE_DECISION",
        rewriteReferences: null,
        transferredCount: 2,
      }),
      null
    );
    expect(status.action).toEqual({ kind: "rewrite-decision", label: "前往选择" });
    expect(status.title).toContain("是否改写旧链接");
  });

  it("surfaces failed attachments with a locate action", () => {
    const status = buildJobStatus(
      jobDetail("job-1", {
        phase: "PARTIALLY_FAILED",
        attachmentCount: 3,
        transferredCount: 2,
        failedCount: 1,
      }),
      null
    );
    expect(status.title).toBe("还有 1 个失败文件待处理");
    expect(status.action).toEqual({ kind: "view-failed", label: "查看失败项" });
  });

  it("offers resume while paused", () => {
    const status = buildJobStatus(
      jobDetail("job-1", { phase: "PAUSED", attachmentCount: 2, transferredCount: 1 }),
      null
    );
    expect(status.title).toBe("任务已暂停，等待你继续");
    expect(status.action).toEqual({ kind: "resume", label: "继续转存" });
  });

  it("describes aborted jobs with operator and reason", () => {
    const status = buildJobStatus(
      jobDetail("job-1", {
        phase: "ABORTED",
        abortedBy: "admin",
        abortedAt: "2026-12-25T10:40:00Z",
        abortReason: "长期卡在等待选择",
        abortedFromPhase: "AWAITING_CONFIRM",
      }),
      null
    );
    expect(status.tone).toBe("danger");
    expect(status.title).toBe("任务已被强制终止");
    expect(status.description).toContain("长期卡在等待选择");
    expect(status.description).toContain("admin");
  });
});
