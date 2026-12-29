import { ERROR_CODES, type MigrationApiError } from "@/api/errors";

export interface SubmitErrorView {
  code?: string;
  title: string;
  message: string;
  items: string[];
}

function stringField(record: Record<string, unknown>, key: string): string {
  const value = record[key];
  return typeof value === "string" ? value : "";
}

function asRecords(value: unknown): Record<string, unknown>[] {
  if (!Array.isArray(value)) return [];
  return value.filter(
    (entry): entry is Record<string, unknown> =>
      typeof entry === "object" && entry !== null && !Array.isArray(entry)
  );
}

/** Builds a structured error panel for failed `POST /jobs` submissions. */
export function buildSubmitErrorView(error: MigrationApiError): SubmitErrorView {
  const details = error.details ?? {};
  if (error.code === ERROR_CODES.MAPPING_CONFLICT) {
    const items = asRecords(details.conflicts).map((conflict) => {
      const oldUrl = stringField(conflict, "oldUrl");
      const names = Array.isArray(conflict.attachmentNames)
        ? conflict.attachmentNames.filter((name): name is string => typeof name === "string")
        : [];
      return `${oldUrl} ← ${names.join("、")}`;
    });
    return {
      code: error.code,
      title: "链接映射存在冲突",
      message: error.message,
      items,
    };
  }

  if (error.code === ERROR_CODES.PRECHECK_INCOMPATIBLE) {
    const items = asRecords(details.items).map((item) => {
      const attachmentName = stringField(item, "attachmentName");
      const reason = stringField(item, "reason");
      const reasonCode = stringField(item, "reasonCode");
      const detail = reason || reasonCode;
      return detail ? `${attachmentName}：${detail}` : attachmentName;
    });
    return {
      code: error.code,
      title: "存在不兼容目标策略的附件",
      message: error.message,
      items,
    };
  }

  if (error.code === ERROR_CODES.ATTACHMENT_NOT_IN_SOURCE_POLICY) {
    const names = Array.isArray(details.attachmentNames)
      ? details.attachmentNames.filter((name): name is string => typeof name === "string")
      : [];
    const reason = stringField(details, "reason");
    return {
      code: error.code,
      title: "所选附件不属于源策略或处于删除中",
      message: error.message,
      items: names.map((name) => (reason ? `${name}：${reason}` : name)),
    };
  }

  return {
    code: error.code,
    title: "提交迁移任务失败",
    message: error.message,
    items: [],
  };
}

/** Extracts active job name from `migration.task.alreadyActive` details. */
export function activeJobNameFrom(error: MigrationApiError): string | undefined {
  const value = error.details?.activeJobName;
  return typeof value === "string" && value ? value : undefined;
}
