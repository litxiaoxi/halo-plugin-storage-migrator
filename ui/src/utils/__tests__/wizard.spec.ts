import { describe, expect, it } from "vitest";
import { ERROR_CODES, MigrationApiError } from "@/api/errors";
import { activeJobNameFrom, buildSubmitErrorView } from "../wizard";

describe("buildSubmitErrorView", () => {
  it("formats mapping conflicts", () => {
    const error = new MigrationApiError("链接映射冲突", {
      code: ERROR_CODES.MAPPING_CONFLICT,
      status: 409,
      details: {
        conflicts: [
          { oldUrl: "https://old/upload/a.png", attachmentNames: ["att-1", "att-2"] },
        ],
      },
    });
    expect(buildSubmitErrorView(error)).toEqual({
      code: ERROR_CODES.MAPPING_CONFLICT,
      title: "链接映射存在冲突",
      message: "链接映射冲突",
      items: ["https://old/upload/a.png ← att-1、att-2"],
    });
  });

  it("formats incompatible precheck items", () => {
    const error = new MigrationApiError("不兼容", {
      code: ERROR_CODES.PRECHECK_INCOMPATIBLE,
      status: 422,
      details: {
        items: [
          { attachmentName: "att-1", reasonCode: "FILE_TOO_LARGE", reason: "文件过大" },
          { attachmentName: "att-2", reasonCode: "TYPE_NOT_ALLOWED" },
        ],
      },
    });
    expect(buildSubmitErrorView(error).items).toEqual([
      "att-1：文件过大",
      "att-2：TYPE_NOT_ALLOWED",
    ]);
  });

  it("formats attachments not in source policy", () => {
    const error = new MigrationApiError("不在源策略", {
      code: ERROR_CODES.ATTACHMENT_NOT_IN_SOURCE_POLICY,
      status: 422,
      details: { attachmentNames: ["att-3"], reason: "policy_mismatch" },
    });
    expect(buildSubmitErrorView(error)).toMatchObject({
      items: ["att-3：policy_mismatch"],
    });
  });

  it("falls back to generic error views", () => {
    const error = new MigrationApiError("服务异常", { code: "unknown", status: 500 });
    expect(buildSubmitErrorView(error)).toEqual({
      code: "unknown",
      title: "提交迁移任务失败",
      message: "服务异常",
      items: [],
    });
  });
});

describe("activeJobNameFrom", () => {
  it("extracts activeJobName from details", () => {
    const error = new MigrationApiError("active", {
      code: ERROR_CODES.TASK_ALREADY_ACTIVE,
      details: { activeJobName: "job-1" },
    });
    expect(activeJobNameFrom(error)).toBe("job-1");
    expect(activeJobNameFrom(new MigrationApiError("x", { code: "unknown" }))).toBeUndefined();
  });
});
