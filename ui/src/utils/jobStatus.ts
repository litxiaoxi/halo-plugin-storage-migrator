import type { JobDetail, JobPhase, ProgressSnapshot } from "@/api/types";
import {
  formatEta,
  formatPercent,
  formatSpeed,
  hasRollbackConflict,
  isRewritingResting,
  oldCleanupMeta,
  oldCleanupSummary,
  targetCleanupMeta,
  transferredCleanupSummary,
} from "@/utils/detail";
import { formatBytes, formatDateTime } from "@/utils/format";
import { isTerminalPhase, phaseMeta } from "@/utils/phase";

/* ------------------------------------------------------------------ steps */

export type JobStepState =
  | "done"
  | "active"
  | "action"
  | "waiting"
  | "todo"
  | "skipped"
  | "danger"
  | "muted";

export interface JobStepView {
  key: string;
  title: string;
  state: JobStepState;
  note?: string;
}

interface StepSeed {
  key: string;
  title: string;
  state: JobStepState;
  note?: string;
}

type StepOverride = Partial<Omit<StepSeed, "key">>;

function withStepDefaults(
  base: StepSeed[],
  overrides: Record<string, StepOverride> = {}
): JobStepView[] {
  return base.map((step) => ({ ...step, ...(overrides[step.key] ?? {}) }));
}

function normalSteps(overrides: Record<string, StepOverride> = {}): JobStepView[] {
  return withStepDefaults(
    [
      { key: "transfer", title: "转存附件", state: "todo" },
      { key: "decide", title: "选择改写", state: "todo" },
      { key: "rewrite", title: "改写链接", state: "todo" },
      { key: "confirm", title: "审查确认", state: "todo" },
      { key: "cleanup", title: "清理旧附件", state: "todo" },
      { key: "done", title: "完成", state: "todo" },
    ],
    overrides
  );
}

function rollbackSteps(overrides: Record<string, StepOverride> = {}): JobStepView[] {
  return withStepDefaults(
    [
      { key: "transfer", title: "转存附件", state: "done" },
      { key: "rollback", title: "回滚记录", state: "todo" },
      { key: "conflicts", title: "处理回滚冲突", state: "todo" },
      { key: "disposition", title: "已转存附件去留", state: "todo" },
      { key: "rolledBack", title: "回滚完成", state: "todo" },
    ],
    overrides
  );
}

function rewriteDecisionNote(job: JobDetail): string {
  return job.rewriteReferences ? "已选择改写" : "不改写";
}

function rewriteStepOverride(job: JobDetail): StepOverride {
  return job.rewriteReferences
    ? { state: "done" }
    : { state: "skipped", note: "未改写" };
}

function newDispositionStepOverride(job: JobDetail): StepOverride {
  if (job.newAttachmentDisposition === "KEEP_NEW") {
    return { state: "done", note: "保留已转存附件" };
  }
  if (job.newAttachmentDisposition === "DELETE_NEW") {
    return { state: "done", note: "删除已转存附件" };
  }
  return { state: "skipped", note: "无需处置" };
}

/** Steps for a non-terminal, non-rollback phase. */
function normalStepsForPhase(job: JobDetail, phase: JobPhase): JobStepView[] {
  switch (phase) {
    case "RUNNING":
      return normalSteps({ transfer: { state: "active", note: "正在转存" } });
    case "PAUSED":
      return normalSteps({
        transfer: {
          state: "action",
          note:
            (job.failedCount ?? 0) > 0
              ? `已暂停 · ${job.failedCount} 个失败待处理`
              : "已暂停，等待继续",
        },
      });
    case "PARTIALLY_FAILED":
      return normalSteps({
        transfer: { state: "waiting", note: `${job.failedCount ?? 0} 个失败待处理` },
      });
    case "CANCELLING":
      return normalSteps({
        transfer: { state: "muted", note: "正在取消" },
        decide: { state: "skipped" },
        rewrite: { state: "skipped" },
        confirm: { state: "skipped" },
        cleanup: { title: "已转存附件处置", state: "skipped" },
        done: { title: "已取消" },
      });
    case "CANCEL_CLEANING":
      return normalSteps({
        transfer: { state: "muted", note: "已停止转存" },
        decide: { state: "skipped" },
        rewrite: { state: "skipped" },
        confirm: { state: "skipped" },
        cleanup: { title: "清理已转存附件", state: "active", note: "正在清理" },
        done: { title: "已取消" },
      });
    case "AWAITING_REWRITE_DECISION":
      return normalSteps({
        transfer: { state: "done" },
        decide: { state: "action", note: "请选择是否改写" },
      });
    case "REWRITING":
      return normalSteps({
        transfer: { state: "done" },
        decide: { state: "done", note: "已选择改写" },
        rewrite: {
          state: "active",
          note:
            (job.rewriteItemCount ?? 0) > 0
              ? `已改写 ${job.rewrittenCount ?? 0} / ${job.rewriteItemCount}`
              : "正在扫描记录",
        },
      });
    case "AWAITING_CONFIRM":
      return normalSteps({
        transfer: { state: "done" },
        decide: { state: "done", note: rewriteDecisionNote(job) },
        rewrite: rewriteStepOverride(job),
        confirm: {
          state: "action",
          note: job.rewriteReferences ? "请检查站点并确认" : "确认并选择旧附件处置",
        },
      });
    case "CLEANING":
      return normalSteps({
        transfer: { state: "done" },
        decide: { state: "done", note: rewriteDecisionNote(job) },
        rewrite: rewriteStepOverride(job),
        confirm: { state: "done" },
        cleanup: { state: "active", note: "正在清理旧附件" },
      });
    case "COMPLETED": {
      const rewrite = rewriteStepOverride(job);
      const cleanupNote =
        job.oldAttachmentDisposition === "DELETE_OLD" ? "已按选择清理" : "保留旧附件";
      return normalSteps({
        transfer: { state: "done" },
        decide: { state: "done", note: rewriteDecisionNote(job) },
        rewrite,
        confirm: { state: "done" },
        cleanup: { state: "done", note: cleanupNote },
        done: { state: "done", note: "迁移完成" },
      });
    }
    default:
      return normalSteps();
  }
}

function rollbackStepsForPhase(job: JobDetail, phase: JobPhase): JobStepView[] {
  const noRewrite: StepOverride = job.rewriteReferences
    ? { state: "done" }
    : { state: "skipped", note: "未改写记录" };
  switch (phase) {
    case "ROLLING_BACK":
      return rollbackSteps({ rollback: { state: "active", note: "正在恢复记录字段" } });
    case "ROLLBACK_AWAITING_CONFLICT":
      return rollbackSteps({
        rollback: noRewrite,
        conflicts: {
          state: "waiting",
          note: `${job.rollbackConflictCount ?? 0} 条待处置`,
        },
      });
    case "ROLLBACK_AWAITING_CHOICE":
      return rollbackSteps({
        rollback: noRewrite,
        conflicts: { state: "done" },
        disposition: {
          state: "action",
          note: `已转存 ${job.transferredCount ?? 0} 个附件`,
        },
      });
    case "ROLLBACK_CLEANING":
      return rollbackSteps({
        rollback: noRewrite,
        conflicts: { state: "done" },
        disposition: newDispositionStepOverride(job),
        rolledBack: { state: "active", note: "正在清理已转存附件" },
      });
    default: // ROLLED_BACK
      return rollbackSteps({
        rollback: noRewrite,
        conflicts: { state: "done" },
        disposition: newDispositionStepOverride(job),
        rolledBack: { state: "done", note: "已恢复旧链接" },
      });
  }
}

function cancelledSteps(job: JobDetail): JobStepView[] {
  const hasTransferred = (job.transferredCount ?? 0) > 0;
  const dispositionStep: StepOverride = hasTransferred
    ? {
        title: "已转存附件处置",
        state: "done",
        note:
          job.newAttachmentDisposition === "DELETE_NEW"
            ? "删除已转存附件"
            : "保留已转存附件",
      }
    : { title: "已转存附件处置", state: "skipped", note: "无已转存附件" };
  return normalSteps({
    transfer: { state: "muted", note: "已取消" },
    decide: { state: "skipped" },
    rewrite: { state: "skipped" },
    confirm: { state: "skipped" },
    cleanup: dispositionStep,
    done: { title: "已取消", state: "done" },
  });
}

function abortedSteps(job: JobDetail): JobStepView[] {
  const from = job.abortedFromPhase;
  let steps: JobStepView[];
  if (!from) {
    steps = normalSteps();
  } else if (from === "ROLLING_BACK" || from === "ROLLBACK_AWAITING_CONFLICT" || from === "ROLLBACK_AWAITING_CHOICE" || from === "ROLLBACK_CLEANING" || from === "ROLLED_BACK") {
    steps = rollbackStepsForPhase(job, from === "ROLLED_BACK" ? "ROLLED_BACK" : from);
  } else if (
    from === "COMPLETED" ||
    from === "CANCELLED" ||
    from === "ABORTED"
  ) {
    steps = normalSteps();
  } else {
    steps = normalStepsForPhase(job, from);
  }
  const stopped = steps.find(
    (step) => step.state === "active" || step.state === "waiting" || step.state === "action"
  );
  if (stopped) {
    stopped.state = "danger";
    stopped.note = "已强制终止";
  } else {
    const next = steps.find((step) => step.state === "todo");
    if (next) {
      next.state = "danger";
      next.note = "已强制终止";
    }
  }
  const last = steps[steps.length - 1];
  if (last) {
    last.title = "已强制终止";
    last.state = "danger";
    last.note = "任务已终止";
  }
  return steps;
}

/** Builds the lifecycle stepper for a job, adapting to cancel/abort/rollback paths. */
export function buildJobSteps(job: JobDetail): JobStepView[] {
  const phase = job.phase;
  if (phase === "ROLLED_BACK" || phase.indexOf("ROLLBACK") === 0 || phase === "ROLLING_BACK") {
    return rollbackStepsForPhase(job, phase);
  }
  if (phase === "CANCELLED") return cancelledSteps(job);
  if (phase === "ABORTED") return abortedSteps(job);
  if (isTerminalPhase(phase)) return normalStepsForPhase(job, phase);
  return normalStepsForPhase(job, phase);
}

/* ----------------------------------------------------------------- status */

export type StatusTone = "action" | "waiting" | "running" | "success" | "danger" | "neutral";

export type StatusActionKind =
  | "confirm"
  | "resume"
  | "rewrite-decision"
  | "view-conflicts"
  | "view-failed"
  | "view-failed-rewrites"
  | "view-choice";

export type ProgressFill = "default" | "warning" | "danger" | "muted";

export interface JobStatusStat {
  label: string;
  value: string;
  tone?: "default" | "success" | "danger" | "warning";
}

export interface JobStatusView {
  tone: StatusTone;
  eyebrow: string;
  title: string;
  description: string;
  stats: JobStatusStat[];
  action?: { kind: StatusActionKind; label: string };
  progress?: { percent: number; label: string; fill: ProgressFill };
  spinning?: boolean;
}

export function oldCleanupSummaryLabel(job?: JobDetail | null): string {
  const summary = oldCleanupSummary(job);
  const parts = Object.entries(summary).map(
    ([state, count]) => `${oldCleanupMeta(state).label} ${count}`
  );
  return parts.length > 0 ? parts.join("、") : "无需清理";
}

export function targetCleanupSummaryLabel(job?: JobDetail | null): string {
  const summary = transferredCleanupSummary(job);
  const parts = Object.entries(summary).map(
    ([state, count]) => `${targetCleanupMeta(state).label} ${count}`
  );
  return parts.length > 0 ? parts.join("、") : "无需清理";
}

function oldDispositionLabel(job: JobDetail): string {
  if (job.oldAttachmentDisposition === "KEEP_OLD") return "保留旧附件";
  if (job.oldAttachmentDisposition === "DELETE_OLD") return "删除旧附件";
  return "尚未选择";
}

function newDispositionLabel(job: JobDetail): string {
  if (job.newAttachmentDisposition === "KEEP_NEW") return "保留已转存附件";
  if (job.newAttachmentDisposition === "DELETE_NEW") return "删除已转存附件";
  return "尚未选择";
}

interface TransferNumbers {
  total: number;
  completed: number;
  succeeded: number;
  failed: number;
  abandoned: number;
  transferredBytes: number;
  totalBytes?: number;
  percent: number;
  speed?: number;
  etaSeconds?: number;
  live: boolean;
}

function transferNumbers(job: JobDetail, progress: ProgressSnapshot | null): TransferNumbers {
  const live = progress?.available === true ? progress : null;
  const total = live?.items?.total ?? job.attachmentCount ?? 0;
  const succeeded = live?.items?.succeeded ?? job.transferredCount ?? 0;
  const failed = live?.items?.failed ?? job.failedCount ?? 0;
  const abandoned = live?.items?.abandoned ?? job.abandonedCount ?? 0;
  const completed = live?.items?.completed ?? succeeded + failed + abandoned;
  const rawTotal = live?.bytes?.totalBytes ?? job.totalBytes;
  const totalBytes = rawTotal === null || rawTotal === undefined ? undefined : rawTotal;
  const transferredBytes = live?.bytes?.transferredBytes ?? job.transferredBytes ?? 0;
  let percent = live?.bytes?.percent;
  if (percent === null || percent === undefined) {
    if (totalBytes && totalBytes > 0) {
      percent = (transferredBytes / totalBytes) * 100;
    } else {
      percent = total > 0 ? (completed / total) * 100 : 0;
    }
  }
  return {
    total,
    completed,
    succeeded,
    failed,
    abandoned,
    transferredBytes,
    totalBytes,
    percent: Math.max(0, Math.min(100, percent)),
    speed: live?.speedBytesPerSecond,
    etaSeconds: live?.etaSeconds ?? undefined,
    live: !!live,
  };
}

function transferStats(counts: TransferNumbers): JobStatusStat[] {
  const stats: JobStatusStat[] = [
    { label: "已完成", value: `${counts.completed} / ${counts.total}` },
    { label: "成功", value: String(counts.succeeded), tone: counts.succeeded > 0 ? "success" : "default" },
  ];
  if (counts.failed > 0) {
    stats.push({ label: "失败", value: String(counts.failed), tone: "danger" });
  }
  if (counts.abandoned > 0) {
    stats.push({ label: "已放弃", value: String(counts.abandoned) });
  }
  if (counts.totalBytes && counts.totalBytes > 0) {
    stats.push({
      label: "已传大小",
      value: `${formatBytes(counts.transferredBytes)} / ${formatBytes(counts.totalBytes)}`,
    });
  }
  return stats;
}

function rewritingStatus(job: JobDetail): JobStatusView {
  const total = job.rewriteItemCount ?? 0;
  const rewritten = job.rewrittenCount ?? 0;
  const failed = job.failedRewriteItemCount ?? 0;
  const excluded = job.excludedRewriteCount ?? 0;
  const percent = total > 0 ? Math.max(0, Math.min(100, (rewritten / total) * 100)) : 0;
  const stats: JobStatusStat[] = [
    { label: "改写项", value: String(total) },
    { label: "已改写", value: String(rewritten), tone: rewritten > 0 ? "success" : "default" },
  ];
  if (failed > 0) stats.push({ label: "失败", value: String(failed), tone: "danger" });
  if (excluded > 0) stats.push({ label: "已排除", value: String(excluded) });
  if (isRewritingResting(job)) {
    if (failed > 0) {
      return {
        tone: "waiting",
        eyebrow: "需要你操作",
        spinning: false,
        title: `还有 ${failed} 条改写项失败待处理`,
        description:
          "请在下方改写项中逐条「重试改写」或「排除该改写项」；失败项全部处置前不会进入待确认，其他改写项不受影响。",
        stats,
        action: { kind: "view-failed-rewrites", label: `查看失败改写项（${failed}）` },
        progress: {
          percent,
          label: total > 0 ? `已改写 ${rewritten} / ${total} 项` : "已扫描可改写记录",
          fill: "warning",
        },
      };
    }
    return {
      tone: "danger",
      eyebrow: "改写受阻",
      spinning: false,
      title: "改写前扫描失败，尚未冻结链接映射",
      description: `${job.error?.message || "扫描记录失败"}。后台定时巡检或重启后会自动重试准备；映射冻结前不会改写任何记录。`,
      stats,
    };
  }
  return {
    tone: "running",
    eyebrow: "进行中",
    spinning: true,
    title: "正在改写链接引用",
    description:
      "正在原位替换全部公开 API 可读扩展记录中的旧链接，不新建快照；全部改写项收敛后自动进入待确认。",
    stats,
    progress: {
      percent,
      label: total > 0 ? `已改写 ${rewritten} / ${total} 项` : "正在扫描可改写记录",
      fill: "default",
    },
  };
}

/**
 * Builds the prominent status banner shown at the top of the job detail page.
 * Waiting phases describe exactly what the operator needs to do next.
 */
export function buildJobStatus(job: JobDetail, progress: ProgressSnapshot | null): JobStatusView {
  const phase = job.phase;
  const transferred = job.transferredCount ?? 0;
  const failed = job.failedCount ?? 0;
  const abandoned = job.abandonedCount ?? 0;

  switch (phase) {
    case "RUNNING": {
      const counts = transferNumbers(job, progress);
      const pieces = [`已完成 ${counts.completed} / ${counts.total} 项`];
      if (counts.live && (counts.speed ?? 0) > 0) {
        pieces.push(`当前速度 ${formatSpeed(counts.speed)}`);
      }
      if (
        counts.live &&
        (counts.speed ?? 0) > 0 &&
        counts.etaSeconds !== null &&
        counts.etaSeconds !== undefined
      ) {
        pieces.push(`预计剩余 ${formatEta(counts.etaSeconds)}`);
      }
      return {
        tone: "running",
        eyebrow: "进行中",
        spinning: true,
        title: "正在转存附件",
        description: `${pieces.join(" · ")}。可暂停任务；在失败项闭环前不会改写任何记录。`,
        stats: transferStats(counts),
        progress: {
          percent: counts.percent,
          label: formatPercent(counts.percent),
          fill: !counts.live ? "muted" : counts.failed > 0 ? "danger" : "default",
        },
      };
    }
    case "PAUSED": {
      const counts = transferNumbers(job, progress);
      return {
        tone: "action",
        eyebrow: "需要你操作",
        title:
          failed > 0
            ? `任务已暂停，仍有 ${failed} 个失败文件待处理`
            : "任务已暂停，等待你继续",
        description:
          "转存已暂停，新的附件不会上传。点击「继续转存」恢复任务；失败项需先继续任务后才能重试，也可取消任务。",
        stats: transferStats(counts),
        action: { kind: "resume", label: "继续转存" },
        progress: {
          percent: counts.percent,
          label: formatPercent(counts.percent),
          fill: counts.live ? "warning" : "muted",
        },
      };
    }
    case "PARTIALLY_FAILED": {
      const counts = transferNumbers(job, progress);
      return {
        tone: "waiting",
        eyebrow: "需要你操作",
        title: `还有 ${failed} 个失败文件待处理`,
        description:
          "请在下方附件项中逐项「重试」或「放弃转存该文件」；失败项全部闭环前不会进入改写、确认或清理阶段，也不会修改或删除任何记录/附件。",
        stats: transferStats(counts),
        action: { kind: "view-failed", label: "查看失败项" },
      };
    }
    case "CANCELLING":
      return {
        tone: "running",
        eyebrow: "进行中",
        spinning: true,
        title: "正在取消任务",
        description:
          "取消中：正在停止后续转存并收敛在途上传，期间不能新建迁移任务；不改写任何非本插件自有的扩展记录，旧附件与源对象全部保留。",
        stats: [
          { label: "已转存附件", value: String(transferred) },
          { label: "在途", value: String(job.inFlightCount ?? 0) },
          ...(failed > 0 ? [{ label: "失败", value: String(failed), tone: "danger" as const }] : []),
          ...(abandoned > 0 ? [{ label: "已放弃", value: String(abandoned) }] : []),
        ],
      };
    case "CANCEL_CLEANING":
      return {
        tone: "running",
        eyebrow: "进行中",
        spinning: true,
        title: "正在清理已转存附件",
        description:
          "取消清理中：正在逐项清理已转存的附件（共享存储对象保留、清理失败项可重试），结果会自动刷新。",
        stats: [
          { label: "已转存附件", value: String(transferred) },
          { label: "清理结果", value: targetCleanupSummaryLabel(job) },
        ],
      };
    case "AWAITING_REWRITE_DECISION":
      return {
        tone: "action",
        eyebrow: "需要你操作",
        title: "附件已全部转存完成，请选择是否改写旧链接",
        description:
          "选择「改写」会把站点文章、页面、评论、菜单与设置中的旧链接原地替换为新 URL；选择「不改写」则仅转存附件。提交前不会修改任何记录。",
        stats: [
          { label: "已转存附件", value: String(transferred), tone: "success" },
          ...(abandoned > 0 ? [{ label: "已放弃", value: String(abandoned) }] : []),
        ],
        action: { kind: "rewrite-decision", label: "前往选择" },
      };
    case "REWRITING":
      return rewritingStatus(job);
    case "AWAITING_CONFIRM": {
      const conflicts = job.rollbackConflictCount ?? 0;
      if (hasRollbackConflict(job)) {
        return {
          tone: "waiting",
          eyebrow: "需要你操作",
          title: `存在 ${conflicts} 条回滚冲突，暂不能确认`,
          description:
            "以下记录在迁移后被外部修改、字段缺失或不再是字符串。请在改写项中逐条选择「覆盖修改」或「跳过该记录」，全部处置后才能确认无误。",
          stats: [
            { label: "待处置冲突", value: String(conflicts), tone: "danger" },
            { label: "已转存附件", value: String(transferred) },
          ],
          action: { kind: "view-conflicts", label: `查看并处置冲突（${conflicts}）` },
        };
      }
      const stats: JobStatusStat[] = [
        { label: "已转存附件", value: `${transferred} / ${job.attachmentCount ?? 0}` },
      ];
      if (job.rewriteReferences) {
        stats.push({
          label: "已改写记录",
          value: String(job.rewrittenCount ?? 0),
          tone: "success",
        });
      } else {
        stats.push({ label: "链接改写", value: "未改写" });
      }
      stats.push({ label: "旧附件处置", value: "尚未选择" });
      return {
        tone: "action",
        eyebrow: "需要你操作",
        title: job.rewriteReferences
          ? "链接改写已完成，等待你确认"
          : "附件已转存完成，等待你确认",
        description: job.rewriteReferences
          ? "请先访问站点文章、页面等检查图片（封面、正文图片与缩略图）是否可以正常访问；确认显示正常后，点击「确认无误」并选择旧附件处置方式。"
          : "未改写旧链接引用。请核对附件与校验结果，点击「确认无误」并选择旧附件处置方式。",
        stats,
        action: { kind: "confirm", label: "确认无误" },
      };
    }
    case "CLEANING":
      return {
        tone: "running",
        eyebrow: "进行中",
        spinning: true,
        title: "正在清理旧附件",
        description:
          "确认无误后正在逐项按零引用扫描、共享存储对象与记录存在性规则清理旧附件，清理结果会自动刷新。",
        stats: [
          { label: "已转存附件", value: String(transferred) },
          { label: "旧附件清理", value: oldCleanupSummaryLabel(job) },
        ],
      };
    case "COMPLETED":
      return {
        tone: "success",
        eyebrow: "已完成",
        title: "任务已完成",
        description: `旧附件处置：${oldDispositionLabel(job)}；旧附件清理结果：${oldCleanupSummaryLabel(job)}；新附件清理结果：${targetCleanupSummaryLabel(job)}。`,
        stats: [
          { label: "已转存附件", value: String(transferred), tone: "success" },
          ...(job.rewriteReferences
            ? [{ label: "已改写记录", value: String(job.rewrittenCount ?? 0) }]
            : []),
        ],
      };
    case "ROLLING_BACK":
      return {
        tone: "running",
        eyebrow: "进行中",
        spinning: true,
        title: "正在回滚任务",
        description:
          "回滚中：正在收敛在途操作并按逆映射恢复记录字段，期间持有全局锁，不能新建迁移任务；不删除旧附件与源对象。",
        stats: [
          { label: "已转存附件", value: String(transferred) },
          { label: "改写项", value: String(job.rewriteItemCount ?? 0) },
        ],
      };
    case "ROLLBACK_AWAITING_CONFLICT": {
      const conflicts = job.rollbackConflictCount ?? 0;
      return {
        tone: "waiting",
        eyebrow: "需要你操作",
        title: `回滚发现 ${conflicts} 条冲突记录，等待逐条处置`,
        description:
          "以下记录在迁移后被外部修改、字段缺失或不再是字符串，回滚不会自动覆盖。请逐条选择「覆盖修改」或「跳过该记录」（无默认值）；处置完成前不会释放全局锁。",
        stats: [
          { label: "待处置冲突", value: String(conflicts), tone: "danger" },
          { label: "已转存附件", value: String(transferred) },
        ],
        action: { kind: "view-conflicts", label: `查看并处置冲突（${conflicts}）` },
      };
    }
    case "ROLLBACK_AWAITING_CHOICE":
      return {
        tone: "action",
        eyebrow: "需要你操作",
        title: "回滚已完成，等待选择已转存附件去留",
        description:
          "记录字段已按逆映射恢复旧链接。已转存到目标策略的新附件需要你明确选择「保留」或「删除」（无默认值），选择后任务才结束并释放全局锁。",
        stats: [
          { label: "已转存附件", value: String(transferred), tone: "warning" },
          { label: "旧附件", value: "全部保留" },
        ],
        action: { kind: "view-choice", label: "前往选择" },
      };
    case "ROLLBACK_CLEANING":
      return {
        tone: "running",
        eyebrow: "进行中",
        spinning: true,
        title: "正在清理已转存附件",
        description:
          "回滚清理中：正在逐项删除因回滚决定删除的新附件（因被引用或共享存储对象将保留），结果会自动刷新。",
        stats: [
          { label: "已转存附件", value: String(transferred) },
          { label: "清理结果", value: targetCleanupSummaryLabel(job) },
        ],
      };
    case "ROLLED_BACK":
      return {
        tone: "neutral",
        eyebrow: "已回滚",
        title: "任务已回滚",
        description: `记录字段已按逆映射恢复旧链接；已转存附件处置：${newDispositionLabel(job)}（清理结果：${targetCleanupSummaryLabel(job)}）；旧附件全部保留。`,
        stats: [
          { label: "已转存附件", value: String(transferred) },
          { label: "新附件处置", value: newDispositionLabel(job) },
        ],
      };
    case "CANCELLED":
      return {
        tone: "neutral",
        eyebrow: "已取消",
        title: "任务已取消",
        description:
          transferred === 0
            ? "无已转存附件：未改写任何非本插件自有的扩展记录，旧附件全部保留。"
            : job.newAttachmentDisposition === "KEEP_NEW"
              ? "已保留已经转存的附件；未改写任何非本插件自有的扩展记录，旧附件全部保留。清理结果见下方附件项。"
              : job.newAttachmentDisposition === "DELETE_NEW"
                ? "已删除已经转存的附件（清理结果见下方附件项）；未改写任何非本插件自有的扩展记录，旧附件全部保留。"
                : "未改写任何非本插件自有的扩展记录，旧附件全部保留。",
        stats: [{ label: "已转存附件", value: String(transferred) }],
      };
    case "ABORTED": {
      const from = job.abortedFromPhase ? phaseMeta(job.abortedFromPhase).label : "未知阶段";
      return {
        tone: "danger",
        eyebrow: "已终止",
        title: "任务已被强制终止",
        description: `管理员 ${job.abortedBy || "—"} 于 ${formatDateTime(job.abortedAt)} 强制终止任务（终止时阶段：${from}，原因：${job.abortReason || "未填写"}）。不会自动恢复扩展记录或删除附件，可在下方「清理与收尾」中重试清理。`,
        stats: [
          { label: "已转存附件", value: String(transferred) },
          ...(job.hasPendingCleanup
            ? [{ label: "待重试清理", value: "存在", tone: "warning" as const }]
            : []),
        ],
      };
    }
    default:
      return {
        tone: "neutral",
        eyebrow: phaseMeta(phase).label,
        title: phaseMeta(phase).label,
        description: phaseMeta(phase).marker?.description || "",
        stats: [],
      };
  }
}
