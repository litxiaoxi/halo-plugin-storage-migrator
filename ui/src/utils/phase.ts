import type { JobPhase } from "@/api/types";

export type PhaseColor = "primary" | "neutral" | "success" | "warning" | "info" | "danger";

export interface PhaseMeta {
  label: string;
  color: PhaseColor;
  /** Terminal phases never hold the global lock. */
  terminal: boolean;
  /** Phases waiting for user action. */
  waiting: boolean;
  /** Short marker shown beside the phase tag. */
  marker?: {
    label: string;
    color: PhaseColor;
    description: string;
  };
}

export const JOB_PHASE_META: Record<JobPhase, PhaseMeta> = {
  RUNNING: {
    label: "转存中",
    color: "primary",
    terminal: false,
    waiting: false,
  },
  PAUSED: {
    label: "已暂停",
    color: "info",
    terminal: false,
    waiting: true,
    marker: {
      label: "等待处理",
      color: "info",
      description: "转存已暂停，可继续、取消或回滚任务",
    },
  },
  PARTIALLY_FAILED: {
    label: "部分失败",
    color: "danger",
    terminal: false,
    waiting: true,
    marker: {
      label: "等待处理",
      color: "warning",
      description: "存在失败附件，等待重试或放弃",
    },
  },
  CANCELLING: {
    label: "取消中",
    color: "warning",
    terminal: false,
    waiting: false,
    marker: {
      label: "进行中",
      color: "info",
      description: "正在停止后续转存并收敛在途上传",
    },
  },
  CANCEL_CLEANING: {
    label: "取消清理中",
    color: "warning",
    terminal: false,
    waiting: false,
    marker: {
      label: "进行中",
      color: "info",
      description: "正在清理已转存的附件",
    },
  },
  AWAITING_REWRITE_DECISION: {
    label: "待选择是否改写",
    color: "info",
    terminal: false,
    waiting: true,
    marker: {
      label: "等待处理",
      color: "info",
      description: "附件已转存完成，请选择是否改写旧链接引用",
    },
  },
  REWRITING: {
    label: "改写中",
    color: "primary",
    terminal: false,
    waiting: false,
  },
  AWAITING_CONFIRM: {
    label: "待确认",
    color: "info",
    terminal: false,
    waiting: true,
    marker: {
      label: "等待处理",
      color: "info",
      description: "链接改写已完成，请检查站点图片可正常访问后点击确认无误",
    },
  },
  CLEANING: {
    label: "清理旧附件中",
    color: "primary",
    terminal: false,
    waiting: false,
  },
  COMPLETED: {
    label: "已完成",
    color: "success",
    terminal: true,
    waiting: false,
  },
  ROLLING_BACK: {
    label: "回滚中",
    color: "primary",
    terminal: false,
    waiting: false,
  },
  ROLLBACK_AWAITING_CONFLICT: {
    label: "待处理回滚冲突",
    color: "danger",
    terminal: false,
    waiting: true,
    marker: {
      label: "等待处理",
      color: "warning",
      description: "回滚发现被外部修改的记录，等待逐条处置",
    },
  },
  ROLLBACK_AWAITING_CHOICE: {
    label: "待选择已转存附件去留",
    color: "info",
    terminal: false,
    waiting: true,
    marker: {
      label: "等待处理",
      color: "info",
      description: "回滚已完成，等待选择已转存附件的去留",
    },
  },
  ROLLBACK_CLEANING: {
    label: "回滚清理中",
    color: "primary",
    terminal: false,
    waiting: false,
  },
  ROLLED_BACK: {
    label: "已回滚",
    color: "neutral",
    terminal: true,
    waiting: false,
  },
  CANCELLED: {
    label: "已取消",
    color: "neutral",
    terminal: true,
    waiting: false,
  },
  ABORTED: {
    label: "已强制终止",
    color: "danger",
    terminal: true,
    waiting: false,
  },
};

export function phaseMeta(phase?: JobPhase | string | null): PhaseMeta {
  if (phase && phase in JOB_PHASE_META) {
    return JOB_PHASE_META[phase as JobPhase];
  }
  return {
    label: phase || "未知",
    color: "neutral",
    terminal: false,
    waiting: false,
  };
}

export function isTerminalPhase(phase?: JobPhase | string | null): boolean {
  return phaseMeta(phase).terminal;
}
