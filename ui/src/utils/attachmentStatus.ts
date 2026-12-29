import type { AttachmentMigrationStatus } from "@/api/types";
import type { PhaseColor } from "@/utils/phase";

export interface AttachmentStatusMeta {
  label: string;
  color: PhaseColor;
}

export const ATTACHMENT_STATUS_META: Record<AttachmentMigrationStatus, AttachmentStatusMeta> = {
  NOT_MIGRATED: { label: "未转存", color: "neutral" },
  IN_PROGRESS: { label: "转存中", color: "primary" },
  FAILED: { label: "转存失败", color: "danger" },
  MIGRATED: { label: "已转存", color: "success" },
};

export function attachmentStatusMeta(status?: string | null): AttachmentStatusMeta {
  if (status && status in ATTACHMENT_STATUS_META) {
    return ATTACHMENT_STATUS_META[status as AttachmentMigrationStatus];
  }
  return ATTACHMENT_STATUS_META.NOT_MIGRATED;
}

