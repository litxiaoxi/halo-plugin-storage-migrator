import type { PolicySummary } from "@/api/types";
import { formatBytes } from "./format";

const VALIDATOR_SOURCE_LABELS: Record<string, string> = {
  LOCAL_VALIDATOR: "内置本地存储校验",
  INFERRED: "通用字段推断",
  NONE: "无可用校验器 / 未识别到限制",
};

export function validatorSourceLabel(source?: string): string {
  if (!source) return "未知";
  return VALIDATOR_SOURCE_LABELS[source] || source;
}

/** Human readable constraint list of a sanitized policy summary. */
export function describePolicyConstraints(policy: PolicySummary): string[] {
  const constraints = policy.constraints;
  const parts: string[] = [];
  if (constraints?.maxFileSize) {
    parts.push(`单文件上限 ${formatBytes(constraints.maxFileSize)}`);
  }
  if (constraints?.allowedFileTypes?.length) {
    parts.push(`允许类型 ${constraints.allowedFileTypes.join(" / ")}`);
  }
  if (constraints?.extensions?.length) {
    parts.push(`允许扩展名 ${constraints.extensions.join(" ")}`);
  }
  if (parts.length === 0) {
    parts.push(
      policy.hasRestrictions ? "已识别到限制（详见目标策略配置）" : "无限制（任意文件可存储）"
    );
  }
  return parts;
}
