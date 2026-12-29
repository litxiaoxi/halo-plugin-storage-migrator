import type {
  ConflictAction,
  ForceFinalizeTarget,
  ItemDetail,
  JobDetail,
  JobPhase,
  LockPurpose,
  OldAttachmentCleanupState,
  RecordRef,
  RewriteConflictReason,
  RewriteItemDetail,
  RewriteItemState,
  SourceCheckStatus,
  TargetCleanupState,
  UploadState,
  VerifyStatus,
} from "@/api/types";
import { isTerminalPhase, type PhaseColor } from "@/utils/phase";

export interface StateMeta {
  label: string;
  color: PhaseColor;
}

export const UPLOAD_STATE_META: Record<UploadState, StateMeta> = {
  PENDING: { label: "待转存", color: "neutral" },
  UPLOADING: { label: "上传中", color: "primary" },
  UPLOADED: { label: "已上传", color: "info" },
  VERIFYING: { label: "校验中", color: "info" },
  TRANSFERRED: { label: "转存成功", color: "success" },
  FAILED: { label: "失败", color: "danger" },
  ABANDONED: { label: "已放弃", color: "neutral" },
};

export const VERIFY_STATUS_META: Record<VerifyStatus, StateMeta> = {
  VERIFIED: { label: "新链接校验通过", color: "success" },
  UNVERIFIABLE: { label: "新链接不可验证", color: "warning" },
};

export const SOURCE_CHECK_META: Record<SourceCheckStatus, StateMeta> = {
  OK: { label: "源附件正常", color: "success" },
  MISSING: { label: "源附件缺失", color: "danger" },
  CHANGED: { label: "源附件已变化", color: "warning" },
};

export const TARGET_CLEANUP_META: Record<TargetCleanupState, StateMeta> = {
  NONE: { label: "无需清理", color: "neutral" },
  PENDING: { label: "新附件待清理", color: "info" },
  CLEANED: { label: "新附件已清理", color: "success" },
  FAILED: { label: "新附件清理失败", color: "danger" },
  RETAINED_REFERENCED: { label: "新附件因被引用保留", color: "warning" },
  RETAINED_SHARED_OBJECT: { label: "新附件因共享存储对象保留", color: "warning" },
  FORCE_REMOVED: { label: "新附件已强制移除", color: "warning" },
};

export const OLD_CLEANUP_META: Record<OldAttachmentCleanupState, StateMeta> = {
  KEPT: { label: "旧附件保留", color: "neutral" },
  PENDING_CLEANUP: { label: "旧附件待清理", color: "info" },
  DELETED: { label: "旧附件已删除", color: "success" },
  CLEANUP_FAILED: { label: "旧附件清理失败", color: "danger" },
  RETAINED_REFERENCED: { label: "旧附件因被引用保留", color: "warning" },
  RETAINED_SHARED_OBJECT: { label: "旧附件因共享存储对象保留", color: "warning" },
  FORCE_REMOVED: { label: "旧附件已强制移除", color: "warning" },
};

export const REWRITE_STATE_META: Record<RewriteItemState, StateMeta> = {
  PENDING: { label: "待处理", color: "neutral" },
  WRITING: { label: "写入中", color: "info" },
  REWRITTEN: { label: "已改写", color: "success" },
  NO_REFERENCE: { label: "无引用", color: "neutral" },
  SKIPPED_DELETED: { label: "记录已删除跳过", color: "neutral" },
  EXCLUDED: { label: "已排除", color: "neutral" },
  FAILED: { label: "改写失败", color: "danger" },
  ROLLBACK_CONFLICT: { label: "回滚冲突", color: "danger" },
  ROLLBACK_SKIPPED_DELETED: { label: "回滚已跳过（记录已删除）", color: "neutral" },
  ROLLBACK_SKIPPED_USER: { label: "回滚已跳过（用户选择）", color: "neutral" },
  ROLLBACK_SKIPPED_UNWRITTEN: { label: "回滚已跳过（未写入）", color: "neutral" },
  ROLLED_BACK: { label: "已回滚", color: "success" },
};

export const CONFLICT_REASON_LABEL: Record<RewriteConflictReason, string> = {
  MODIFIED: "字段已被修改",
  MISSING: "字段路径不存在",
  NOT_STRING: "字段不再是字符串",
};

export const CONFLICT_ACTION_META: Record<ConflictAction, { label: string; description: string }> = {
  OVERWRITE: {
    label: "覆盖修改",
    description: "对受影响字段逆映射恢复旧 URL，保留该记录的其他内容修改",
  },
  SKIP: {
    label: "跳过该记录",
    description: "保持当前内容不变，不做恢复",
  },
};

export function uploadMeta(state?: UploadState | string | null): StateMeta {
  if (state && state in UPLOAD_STATE_META) {
    return UPLOAD_STATE_META[state as UploadState];
  }
  return { label: state || "未知", color: "neutral" };
}

export function verifyMeta(status?: VerifyStatus | string | null): StateMeta {
  if (status && status in VERIFY_STATUS_META) {
    return VERIFY_STATUS_META[status as VerifyStatus];
  }
  return { label: status || "未知", color: "neutral" };
}

export function sourceCheckMeta(status?: SourceCheckStatus | string | null): StateMeta {
  if (status && status in SOURCE_CHECK_META) {
    return SOURCE_CHECK_META[status as SourceCheckStatus];
  }
  return { label: status || "未知", color: "neutral" };
}

export function targetCleanupMeta(state?: TargetCleanupState | string | null): StateMeta {
  if (state && state in TARGET_CLEANUP_META) {
    return TARGET_CLEANUP_META[state as TargetCleanupState];
  }
  return { label: state || "未知", color: "neutral" };
}

export function oldCleanupMeta(state?: OldAttachmentCleanupState | string | null): StateMeta {
  if (state && state in OLD_CLEANUP_META) {
    return OLD_CLEANUP_META[state as OldAttachmentCleanupState];
  }
  return { label: state || "未知", color: "neutral" };
}

export function rewriteStateMeta(state?: RewriteItemState | string | null): StateMeta {
  if (state && state in REWRITE_STATE_META) {
    return REWRITE_STATE_META[state as RewriteItemState];
  }
  return { label: state || "未知", color: "neutral" };
}

export function lockPurposeLabel(purpose?: LockPurpose | string | null): string {
  if (purpose === "MIGRATION") return "迁移任务";
  if (purpose === "CLEANUP_RETRY") return "终态清理重试";
  return purpose || "未知";
}

/** Formats a transfer speed with automatic unit conversion. */
export function formatSpeed(bytesPerSecond?: number | null): string {
  if (bytesPerSecond === null || bytesPerSecond === undefined || Number.isNaN(bytesPerSecond)) {
    return "0 B/s";
  }
  if (bytesPerSecond <= 0) {
    return "0 B/s";
  }
  const units = ["B/s", "KB/s", "MB/s", "GB/s", "TB/s"] as const;
  let size = bytesPerSecond;
  let index = 0;
  while (size >= 1024 && index < units.length - 1) {
    size /= 1024;
    index += 1;
  }
  if (index === 0) {
    return `${Math.round(size)} ${units[0]}`;
  }
  const digits = size >= 100 ? 0 : size >= 10 ? 1 : 2;
  return `${size.toFixed(digits)} ${units[index]}`;
}

/** Formats an estimated remaining duration. */
export function formatEta(seconds?: number | null): string {
  if (seconds === null || seconds === undefined || Number.isNaN(seconds) || seconds < 0) {
    return "—";
  }
  const total = Math.round(seconds);
  if (total < 60) {
    return `${total} 秒`;
  }
  const minutes = Math.floor(total / 60);
  const remaining = total % 60;
  if (minutes < 60) {
    return remaining > 0 ? `${minutes} 分 ${remaining} 秒` : `${minutes} 分钟`;
  }
  const hours = Math.floor(minutes / 60);
  const restMinutes = minutes % 60;
  return restMinutes > 0 ? `${hours} 小时 ${restMinutes} 分` : `${hours} 小时`;
}

export function formatPercent(value?: number | null): string {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return "—";
  }
  const clamped = Math.max(0, Math.min(100, value));
  return `${clamped.toFixed(clamped >= 100 || clamped === 0 ? 0 : 1)}%`;
}

export function shortHash(value?: string | null): string {
  if (!value) return "—";
  if (value.length <= 16) return value;
  return `${value.slice(0, 12)}…`;
}

/** Only allows http(s) URLs and root-relative site paths in anchors. */
export function safeLink(value?: string | null): string | undefined {
  if (!value) return undefined;
  const trimmed = value.trim();
  if (!trimmed) return undefined;
  if (/^https?:\/\/[^\s]+$/i.test(trimmed)) {
    return trimmed;
  }
  if (/^\/(?!\/)[^\s]*$/.test(trimmed)) {
    return trimmed;
  }
  return undefined;
}

/**
 * Returns the Halo Console editor link for content records that have one.
 * Other models only expose their public permalink.
 */
export function editorUrl(record?: Pick<RecordRef, "group" | "version" | "kind" | "name"> | null): string | null {
  if (!record?.name) return null;
  if (record.group === "content.halo.run" && (record.version === undefined || record.version === "v1alpha1")) {
    if (record.kind === "Post") {
      return `/console/posts/editor?name=${encodeURIComponent(record.name)}`;
    }
    if (record.kind === "SinglePage") {
      return `/console/single-pages/editor?name=${encodeURIComponent(record.name)}`;
    }
  }
  return null;
}

export function isTransferPhase(phase?: JobPhase | string | null): boolean {
  return phase === "RUNNING" || phase === "PAUSED";
}

export function isCancelAllowed(phase?: JobPhase | string | null): boolean {
  return phase === "RUNNING" || phase === "PAUSED" || phase === "PARTIALLY_FAILED";
}

/**
 * Rollback is only offered after the link rewrite stage concludes
 * (AWAITING_CONFIRM: rewriting finished, or the operator chose not to rewrite).
 */
export function isRollbackAllowed(phase?: JobPhase | string | null): boolean {
  return phase === "AWAITING_CONFIRM";
}

export function isItemRetryPhase(phase?: JobPhase | string | null): boolean {
  return phase === "RUNNING" || phase === "PARTIALLY_FAILED";
}

export function isItemAbandonPhase(phase?: JobPhase | string | null): boolean {
  return phase === "RUNNING" || phase === "PAUSED" || phase === "PARTIALLY_FAILED";
}

export function isForceAbortAllowed(phase?: JobPhase | string | null): boolean {
  return !!phase && !isTerminalPhase(phase);
}

export function isWaitingPhase(phase?: JobPhase | string | null): boolean {
  return (
    phase === "PAUSED" ||
    phase === "PARTIALLY_FAILED" ||
    phase === "AWAITING_REWRITE_DECISION" ||
    phase === "AWAITING_CONFIRM" ||
    phase === "ROLLBACK_AWAITING_CONFLICT" ||
    phase === "ROLLBACK_AWAITING_CHOICE"
  );
}

/** Active phases that progress automatically and require detail polling. */
const ACTIVE_DETAIL_PHASES: JobPhase[] = [
  "CANCELLING",
  "CANCEL_CLEANING",
  "CLEANING",
  "ROLLING_BACK",
  "ROLLBACK_CLEANING",
];

/**
 * REWRITING has stopped driving progress on its own: failed rewrite items
 * await retry/exclude, or the preparation scan failed and awaits the
 * background patrol.
 */
export function isRewritingResting(job?: JobDetail | null): boolean {
  if (!job || job.phase !== "REWRITING") return false;
  if ((job.failedRewriteItemCount ?? 0) > 0) return true;
  return job.error?.code === "SCAN_FAILED";
}

export function shouldPollProgress(phase?: JobPhase | string | null): boolean {
  return isTransferPhase(phase);
}

export function shouldPollDetail(job?: JobDetail | null): boolean {
  if (!job) return false;
  if (isTransferPhase(job.phase)) return true;
  if (job.phase === "REWRITING") return !isRewritingResting(job);
  if (ACTIVE_DETAIL_PHASES.includes(job.phase)) return true;
  if (job.activeLock?.purpose === "CLEANUP_RETRY") return true;
  return false;
}

export function hasRollbackConflict(job?: JobDetail | null): boolean {
  if (job?.rollbackConflictCount !== undefined) {
    return job.rollbackConflictCount > 0;
  }
  return (job?.rewriteItems ?? []).some((item) => item.state === "ROLLBACK_CONFLICT");
}

export function conflictRewriteItems(job?: JobDetail | null): RewriteItemDetail[] {
  return (job?.rewriteItems ?? []).filter((item) => item.state === "ROLLBACK_CONFLICT");
}

export function failedItems(job?: JobDetail | null): ItemDetail[] {
  return (job?.items ?? []).filter((item) => item.uploadState === "FAILED");
}

export function transferredItems(job?: JobDetail | null): ItemDetail[] {
  return (job?.items ?? []).filter((item) => item.uploadState === "TRANSFERRED");
}

export function transferredCleanupSummary(job?: JobDetail | null): Record<string, number> {
  if (job?.targetCleanupSummary) {
    return job.targetCleanupSummary;
  }
  const summary: Record<string, number> = {};
  for (const item of transferredItems(job)) {
    const state = item.targetCleanupState || "NONE";
    summary[state] = (summary[state] ?? 0) + 1;
  }
  return summary;
}

export function oldCleanupSummary(job?: JobDetail | null): Record<string, number> {
  if (job?.oldAttachmentCleanupSummary) {
    return job.oldAttachmentCleanupSummary;
  }
  const summary: Record<string, number> = {};
  for (const item of job?.items ?? []) {
    const state = item.oldAttachmentCleanupState;
    if (!state) continue;
    summary[state] = (summary[state] ?? 0) + 1;
  }
  return summary;
}

export function canForceFinalizeOld(item: ItemDetail): boolean {
  return item.oldAttachmentCleanupState === "CLEANUP_FAILED";
}

export function canForceFinalizeNew(item: ItemDetail): boolean {
  return item.targetCleanupState === "FAILED";
}

export function canForceFinalizeItem(item: ItemDetail): boolean {
  return canForceFinalizeOld(item) || canForceFinalizeNew(item);
}

export function showCleanupCard(job?: JobDetail | null): boolean {
  if (!job) return false;
  if (job.activeLock?.purpose === "CLEANUP_RETRY") return true;
  if (!isTerminalPhase(job.phase)) return false;
  return job.hasPendingCleanup || job.hasRetainedReferenced;
}

export function rewriteDecisionLabel(value?: boolean | null): string {
  if (value === true) return "改写链接引用";
  if (value === false) return "不改写链接引用";
  return "待选择是否改写";
}

export function rewriteItemCanRetry(job: JobDetail, item: RewriteItemDetail): boolean {
  return job.phase === "REWRITING" && item.state === "FAILED";
}

export function rewriteItemCanExclude(job: JobDetail, item: RewriteItemDetail): boolean {
  return job.phase === "REWRITING" && item.state === "FAILED";
}

export function rewriteItemCanRollback(job: JobDetail, item: RewriteItemDetail): boolean {
  return job.phase === "AWAITING_CONFIRM" && item.state === "REWRITTEN";
}

export function rewriteItemHasConflict(job: JobDetail, item: RewriteItemDetail): boolean {
  return (
    item.state === "ROLLBACK_CONFLICT" &&
    (job.phase === "ROLLBACK_AWAITING_CONFLICT" || job.phase === "AWAITING_CONFIRM")
  );
}

/** Counts items in a cleanup state map, returning `0` when missing. */
export function countState(summary: Record<string, number>, state: string): number {
  return summary[state] ?? 0;
}

export const CLEANUP_RETRY_KEYS = {
  retry: "cleanup-retry",
  rescan: "cleanup-rescan",
  forceAbort: "force-abort",
} as const;

export function actionKey(prefix: string, name: string): string {
  return `${prefix}:${name}`;
}

export function jobTargetLabel(job: Pick<JobDetail, "sourcePolicyName" | "targetPolicyName">): string {
  return `${job.sourcePolicyName || "—"} → ${job.targetPolicyName || "—"}`;
}
