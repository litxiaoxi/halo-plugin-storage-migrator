import { Toast } from "@halo-dev/components";
import { isAxiosError } from "axios";
import type { ApiErrorBody } from "./types";

/**
 * Stable error codes defined by the plugin API contract (api.md §1.7).
 * Values must match the backend `ErrorCodes` class exactly.
 */
export const ERROR_CODES = {
  REQUEST_INVALID: "migration.request.invalid",
  JOB_NOT_FOUND: "migration.job.notFound",
  ITEM_NOT_FOUND: "migration.item.notFound",
  REWRITE_ITEM_NOT_FOUND: "migration.rewriteItem.notFound",
  POLICY_NOT_FOUND: "migration.policy.notFound",
  ATTACHMENT_NOT_FOUND: "migration.attachment.notFound",
  SELECTION_NOT_FOUND: "migration.selection.notFound",
  ANALYSIS_NOT_FOUND: "migration.analysis.notFound",
  TASK_ALREADY_ACTIVE: "migration.task.alreadyActive",
  MAPPING_CONFLICT: "migration.mapping.conflict",
  JOB_INVALID_STATE: "migration.job.invalidState",
  ROLLBACK_CONFLICT: "migration.rollback.conflict",
  CLEANUP_PENDING: "migration.cleanup.pending",
  CLEANUP_ANOTHER_TASK_RUNNING: "migration.cleanup.anotherTaskRunning",
  CONFIRM_HEALTH_CHECK_FAILED: "migration.confirm.healthCheckFailed",
  PRECHECK_INCOMPATIBLE: "migration.precheck.incompatible",
  ATTACHMENT_NOT_IN_SOURCE_POLICY: "migration.request.attachmentNotInSourcePolicy",
  DISPOSITION_REQUIRED: "migration.job.dispositionRequired",
  ACK_REQUIRED: "migration.job.ackRequired",
  UNVERIFIABLE_ACK_REQUIRED: "migration.job.unverifiableAckRequired",
  CONFIRM_REQUIRED: "migration.job.confirmRequired",
  REASON_REQUIRED: "migration.job.reasonRequired",
  INTERNAL: "migration.internal",
} as const;

/** Chinese fallback messages keyed by backend error code. */
export const ERROR_MESSAGES: Record<string, string> = {
  [ERROR_CODES.REQUEST_INVALID]: "请求参数不合法，请检查后重试",
  [ERROR_CODES.JOB_NOT_FOUND]: "迁移任务不存在或已被移除",
  [ERROR_CODES.ITEM_NOT_FOUND]: "附件项不存在",
  [ERROR_CODES.REWRITE_ITEM_NOT_FOUND]: "改写项不存在",
  [ERROR_CODES.POLICY_NOT_FOUND]: "存储策略不存在",
  [ERROR_CODES.ATTACHMENT_NOT_FOUND]: "附件不存在或已被删除",
  [ERROR_CODES.SELECTION_NOT_FOUND]: "选择快照不存在或已失效",
  [ERROR_CODES.ANALYSIS_NOT_FOUND]: "分析任务不存在或已失效",
  [ERROR_CODES.TASK_ALREADY_ACTIVE]: "已有未收尾的迁移任务，暂不能新建任务",
  [ERROR_CODES.MAPPING_CONFLICT]: "所选附件存在链接映射冲突，请调整选择后重试",
  [ERROR_CODES.JOB_INVALID_STATE]: "当前任务阶段不允许该操作",
  [ERROR_CODES.ROLLBACK_CONFLICT]: "记录在迁移后被外部修改，需要选择冲突处置方式",
  [ERROR_CODES.CLEANUP_PENDING]: "上次残留清理仍未完成，请稍后重试",
  [ERROR_CODES.CLEANUP_ANOTHER_TASK_RUNNING]: "已有清理重试任务正在执行，请稍后重试",
  [ERROR_CODES.CONFIRM_HEALTH_CHECK_FAILED]: "健康校验存在失败项，无法确认无误",
  [ERROR_CODES.PRECHECK_INCOMPATIBLE]: "存在不兼容目标策略的附件",
  [ERROR_CODES.ATTACHMENT_NOT_IN_SOURCE_POLICY]: "所选附件不属于源存储策略或处于删除中",
  [ERROR_CODES.DISPOSITION_REQUIRED]: "请选择附件去留处置方式",
  [ERROR_CODES.ACK_REQUIRED]: "请确认旧链接将失效的风险",
  [ERROR_CODES.UNVERIFIABLE_ACK_REQUIRED]: "存在不可验证项，请显式确认后继续",
  [ERROR_CODES.CONFIRM_REQUIRED]: "管理员应急操作需要显式确认",
  [ERROR_CODES.REASON_REQUIRED]: "管理员应急操作需要填写原因",
  [ERROR_CODES.INTERNAL]: "服务端内部错误，请稍后重试",
};

const HTTP_FALLBACK_MESSAGES: Record<number, string> = {
  400: "请求格式不正确",
  401: "未登录或登录已过期，请重新登录",
  403: "无权限执行该操作（仅管理员可用）",
  404: "请求的资源不存在",
  409: "当前状态与操作冲突，请刷新后重试",
  412: "前置校验未通过，无法继续",
  422: "业务校验未通过，请检查后重试",
  500: "服务端内部错误，请稍后重试",
};

export interface MigrationApiErrorOptions {
  code: string;
  status?: number;
  details?: Record<string, unknown>;
  cause?: unknown;
}

/**
 * Normalized error thrown by the plugin request layer. Exposes the stable
 * backend `code` and structured `details` so views can branch on them.
 */
export class MigrationApiError extends Error {
  readonly code: string;

  readonly status?: number;

  readonly details?: Record<string, unknown>;

  readonly cause?: unknown;

  constructor(message: string, options: MigrationApiErrorOptions) {
    super(message);
    this.name = "MigrationApiError";
    this.code = options.code;
    this.status = options.status;
    this.details = options.details;
    this.cause = options.cause;
  }

  get isUnauthorized(): boolean {
    return this.status === 401;
  }

  get isForbidden(): boolean {
    return this.status === 403;
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function readApiErrorBody(data: unknown): ApiErrorBody | undefined {
  if (!isRecord(data)) {
    return undefined;
  }
  if (typeof data.code !== "string" || !data.code) {
    return undefined;
  }
  const message = typeof data.message === "string" ? data.message : "";
  const details = isRecord(data.details) ? data.details : undefined;
  return { code: data.code, message, details };
}

function extractStandardMessage(data: unknown): string | undefined {
  if (typeof data === "string") {
    const trimmed = data.trim();
    if (trimmed && !trimmed.startsWith("<")) {
      return trimmed;
    }
    return undefined;
  }
  if (!isRecord(data)) {
    return undefined;
  }
  for (const key of ["message", "detail", "title"]) {
    const value = data[key];
    if (typeof value === "string" && value.trim()) {
      return value.trim();
    }
  }
  return undefined;
}

/** Converts unknown failures into a normalized {@link MigrationApiError}. */
export function normalizeApiError(
  error: unknown,
  fallbackMessage = "操作失败，请稍后重试"
): MigrationApiError {
  if (error instanceof MigrationApiError) {
    return error;
  }
  if (isAxiosError(error)) {
    const status = error.response?.status;
    const data = error.response?.data;
    const body = readApiErrorBody(data);
    if (body) {
      const message =
        body.message ||
        ERROR_MESSAGES[body.code] ||
        (status ? HTTP_FALLBACK_MESSAGES[status] : undefined) ||
        fallbackMessage;
      return new MigrationApiError(message, {
        code: body.code,
        status,
        details: body.details,
        cause: error,
      });
    }
    if (!error.response) {
      return new MigrationApiError("网络连接失败，请检查网络后重试", {
        code: "network.error",
        cause: error,
      });
    }
    if (status === 401 || status === 403) {
      return new MigrationApiError(HTTP_FALLBACK_MESSAGES[status]!, {
        code: `http.${status}`,
        status,
        cause: error,
      });
    }
    const message =
      extractStandardMessage(data) ||
      (status ? HTTP_FALLBACK_MESSAGES[status] : undefined) ||
      fallbackMessage;
    return new MigrationApiError(message, {
      code: status ? `http.${status}` : "http.error",
      status,
      cause: error,
    });
  }
  if (error instanceof Error && error.message) {
    return new MigrationApiError(error.message, { code: "unknown", cause: error });
  }
  return new MigrationApiError(fallbackMessage, { code: "unknown" });
}

/** Returns a user-facing Chinese message for any thrown value. */
export function apiErrorMessage(error: unknown, fallbackMessage?: string): string {
  return normalizeApiError(error, fallbackMessage).message;
}

/** Shows a Toast for the error and returns the normalized error. */
export function notifyApiError(error: unknown, fallbackMessage?: string): MigrationApiError {
  const normalized = normalizeApiError(error, fallbackMessage);
  Toast.error(normalized.message);
  return normalized;
}

/** Shows a success Toast. */
export function notifySuccess(message: string): void {
  Toast.success(message);
}

/** Shows a warning Toast. */
export function notifyWarning(message: string): void {
  Toast.warning(message);
}

export function errorDetails(error: MigrationApiError): Record<string, unknown> {
  return error.details ?? {};
}

export function detailStringList(
  details: Record<string, unknown>,
  key: string
): string[] {
  const value = details[key];
  if (!Array.isArray(value)) {
    return [];
  }
  return value.filter((item): item is string => typeof item === "string");
}
