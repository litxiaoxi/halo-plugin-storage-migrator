import { describe, expect, it } from "vitest";
import {
  attachmentLabel,
  formatBytes,
  formatDateTime,
  formatInteger,
  formatModelCounts,
  formatModelRef,
  modelKey,
} from "../format";
import { isTerminalPhase, JOB_PHASE_META, phaseMeta } from "../phase";
import { describePolicyConstraints, validatorSourceLabel } from "../policy";
import { policy } from "@/test/factories";

describe("format helpers", () => {
  it("formats bytes across units", () => {
    expect(formatBytes(null)).toBe("—");
    expect(formatBytes(undefined)).toBe("—");
    expect(formatBytes(0)).toBe("0 B");
    expect(formatBytes(512)).toBe("512 B");
    expect(formatBytes(1024)).toBe("1.00 KB");
    expect(formatBytes(10485760)).toBe("10.0 MB");
    expect(formatBytes(1073741824)).toBe("1.00 GB");
  });

  it("formats timestamps and integers", () => {
    expect(formatDateTime(null)).toBe("—");
    const formatted = formatDateTime("2026-12-25T10:30:00Z");
    expect(formatted).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
    expect(formatDateTime("not-a-date")).toBe("not-a-date");
    expect(formatInteger(12345)).toBe("12,345");
    expect(formatInteger(null)).toBe("0");
  });

  it("formats model locators and counts", () => {
    expect(formatModelRef({ group: "content.halo.run", version: "v1alpha1", kind: "Post" })).toBe(
      "content.halo.run/v1alpha1/Post"
    );
    expect(formatModelRef({ group: "", version: "v1alpha1", kind: "ConfigMap" })).toBe(
      "core/v1alpha1/ConfigMap"
    );
    expect(formatModelRef({ kind: "OnlyKind" })).toBe("OnlyKind");
    expect(modelKey({ group: "", version: "v1alpha1", kind: "ConfigMap" })).toBe(
      "/v1alpha1/ConfigMap"
    );
    expect(
      formatModelCounts([
        { group: "g", version: "v1alpha1", kind: "Post", recordCount: 2 },
        { group: "", version: "v1alpha1", kind: "ConfigMap", recordCount: 1 },
      ])
    ).toBe("Post 2、ConfigMap 1");
    expect(formatModelCounts([])).toBe("");
    expect(attachmentLabel({ displayName: "Cover", name: "att-1" })).toBe("Cover");
    expect(attachmentLabel({ name: "att-1" })).toBe("att-1");
  });
});

describe("phase metadata", () => {
  it("covers all 17 phases", () => {
    expect(Object.keys(JOB_PHASE_META)).toHaveLength(17);
    expect(JOB_PHASE_META.RUNNING.label).toBe("转存中");
    expect(JOB_PHASE_META.AWAITING_REWRITE_DECISION.label).toBe("待选择是否改写");
    expect(JOB_PHASE_META.COMPLETED.label).toBe("已完成");
  });

  it("marks terminal phases", () => {
    expect(isTerminalPhase("COMPLETED")).toBe(true);
    expect(isTerminalPhase("ROLLED_BACK")).toBe(true);
    expect(isTerminalPhase("CANCELLED")).toBe(true);
    expect(isTerminalPhase("ABORTED")).toBe(true);
    expect(isTerminalPhase("RUNNING")).toBe(false);
    expect(isTerminalPhase("ROLLBACK_AWAITING_CHOICE")).toBe(false);
  });

  it("provides pending and in-progress markers", () => {
    for (const phase of [
      "PAUSED",
      "PARTIALLY_FAILED",
      "AWAITING_CONFIRM",
      "ROLLBACK_AWAITING_CONFLICT",
      "ROLLBACK_AWAITING_CHOICE",
    ] as const) {
      expect(phaseMeta(phase).waiting).toBe(true);
      expect(phaseMeta(phase).marker?.label).toBe("等待处理");
    }
    for (const phase of ["CANCELLING", "CANCEL_CLEANING"] as const) {
      expect(phaseMeta(phase).marker?.label).toBe("进行中");
    }
    expect(phaseMeta("UNKNOWN_PHASE")).toMatchObject({
      label: "UNKNOWN_PHASE",
      color: "neutral",
      terminal: false,
    });
    expect(phaseMeta(null).label).toBe("未知");
  });
});

describe("policy helpers", () => {
  it("describes constraints and validator sources", () => {
    expect(describePolicyConstraints(policy())).toEqual([
      "单文件上限 10.0 MB",
      "允许类型 IMAGE",
    ]);
    expect(
      describePolicyConstraints(
        policy({
          hasRestrictions: true,
          constraints: { maxFileSize: 1024, extensions: [".png", ".jpg"] },
        })
      )
    ).toEqual(["单文件上限 1.00 KB", "允许扩展名 .png .jpg"]);
    expect(
      describePolicyConstraints(policy({ hasRestrictions: false, constraints: {} }))
    ).toEqual(["无限制（任意文件可存储）"]);
    expect(validatorSourceLabel("LOCAL_VALIDATOR")).toBe("内置本地存储校验");
    expect(validatorSourceLabel("INFERRED")).toBe("通用字段推断");
    expect(validatorSourceLabel("NONE")).toBe("无可用校验器 / 未识别到限制");
    expect(validatorSourceLabel("CUSTOM")).toBe("CUSTOM");
  });
});
