const BYTE_UNITS = ["B", "KB", "MB", "GB", "TB"] as const;

/** Formats a byte count with automatic unit conversion. */
export function formatBytes(value?: number | null): string {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return "—";
  }
  if (value <= 0) {
    return "0 B";
  }
  let size = value;
  let unitIndex = 0;
  while (size >= 1024 && unitIndex < BYTE_UNITS.length - 1) {
    size /= 1024;
    unitIndex += 1;
  }
  if (unitIndex === 0) {
    return `${Math.round(size)} B`;
  }
  const digits = size >= 100 ? 0 : size >= 10 ? 1 : 2;
  return `${size.toFixed(digits)} ${BYTE_UNITS[unitIndex]}`;
}

function pad(value: number): string {
  return value.toString().padStart(2, "0");
}

/** Formats an RFC 3339 timestamp in the browser's local timezone. */
export function formatDateTime(value?: string | null): string {
  if (!value) {
    return "—";
  }
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) {
    return value;
  }
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(
    date.getHours()
  )}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
}

/** Formats an integer with thousands separators. */
export function formatInteger(value?: number | null): string {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return "0";
  }
  return value.toLocaleString("zh-CN");
}

/** Formats a full model locator `group/version/kind`. */
export function formatModelRef(model: {
  group?: string;
  version?: string;
  kind: string;
}): string {
  if (model.version === undefined) {
    return model.kind;
  }
  const group = model.group || "core";
  return `${group}/${model.version}/${model.kind}`;
}

/** Stable filter key of a model locator. */
export function modelKey(model: {
  group?: string;
  version?: string;
  kind: string;
}): string {
  return `${model.group ?? ""}/${model.version ?? ""}/${model.kind}`;
}

/** Formats byModel records counts as `Kind N、Kind M`. */
export function formatModelCounts(
  counts?: { group?: string; version?: string; kind: string; recordCount: number }[]
): string {
  if (!counts || counts.length === 0) {
    return "";
  }
  return counts.map((item) => `${item.kind} ${item.recordCount}`).join("、");
}

/** Formats the shortened display name of an attachment. */
export function attachmentLabel(item: {
  displayName?: string;
  name?: string;
  attachmentName?: string;
}): string {
  return item.displayName || item.attachmentName || item.name || "—";
}
