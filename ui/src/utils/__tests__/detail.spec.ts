import { describe, expect, it } from "vitest";
import { jobDetail, itemDetail, rewriteItemDetail } from "@/test/factories";
import {
  canForceFinalizeItem,
  editorUrl,
  formatEta,
  formatPercent,
  formatSpeed,
  isCancelAllowed,
  isRollbackAllowed,
  oldCleanupMeta,
  rewriteItemCanRollback,
  safeLink,
  shouldPollDetail,
  shouldPollProgress,
  showCleanupCard,
  targetCleanupMeta,
  uploadMeta,
} from "@/utils/detail";
import { isTerminalPhase } from "@/utils/phase";

describe("detail utils", () => {
  it("formats speed, eta and percent", () => {
    expect(formatSpeed(0)).toBe("0 B/s");
    expect(formatSpeed(512)).toBe("512 B/s");
    expect(formatSpeed(1024)).toBe("1.00 KB/s");
    expect(formatSpeed(2097152)).toBe("2.00 MB/s");
    expect(formatSpeed(null)).toBe("0 B/s");
    expect(formatEta(25)).toBe("25 秒");
    expect(formatEta(65)).toBe("1 分 5 秒");
    expect(formatEta(3720)).toBe("1 小时 2 分");
    expect(formatEta(undefined)).toBe("—");
    expect(formatPercent(50)).toBe("50.0%");
    expect(formatPercent(100)).toBe("100%");
    expect(formatPercent(0)).toBe("0%");
  });

  it("maps state labels and colors", () => {
    expect(uploadMeta("TRANSFERRED")).toEqual({ label: "转存成功", color: "success" });
    expect(oldCleanupMeta("CLEANUP_FAILED").label).toBe("旧附件清理失败");
    expect(targetCleanupMeta("RETAINED_REFERENCED").label).toBe("新附件因被引用保留");
  });

  it("builds editor links only for posts and single pages", () => {
    expect(
      editorUrl({ group: "content.halo.run", version: "v1alpha1", kind: "Post", name: "p1" })
    ).toBe("/console/posts/editor?name=p1");
    expect(
      editorUrl({
        group: "content.halo.run",
        version: "v1alpha1",
        kind: "SinglePage",
        name: "about us",
      })
    ).toBe("/console/single-pages/editor?name=about%20us");
    expect(editorUrl({ group: "", version: "v1alpha1", kind: "ConfigMap", name: "c1" })).toBeNull();
  });

  it("only allows http(s) and root-relative links", () => {
    expect(safeLink("https://cdn.example.com/a.png")).toBe("https://cdn.example.com/a.png");
    expect(safeLink("/upload/a.png")).toBe("/upload/a.png");
    expect(safeLink("javascript:alert(1)")).toBeUndefined();
    expect(safeLink("//evil.example.com/a")).toBeUndefined();
    expect(safeLink("")).toBeUndefined();
  });

  it("evaluates phase capabilities and polling needs", () => {
    expect(isCancelAllowed("RUNNING")).toBe(true);
    expect(isCancelAllowed("PAUSED")).toBe(true);
    expect(isCancelAllowed("PARTIALLY_FAILED")).toBe(true);
    expect(isCancelAllowed("REWRITING")).toBe(false);
    expect(isRollbackAllowed("AWAITING_CONFIRM")).toBe(true);
    expect(isRollbackAllowed("RUNNING")).toBe(false);
    expect(isRollbackAllowed("PAUSED")).toBe(false);
    expect(isRollbackAllowed("PARTIALLY_FAILED")).toBe(false);
    expect(isRollbackAllowed("AWAITING_REWRITE_DECISION")).toBe(false);
    expect(isRollbackAllowed("REWRITING")).toBe(false);
    expect(isRollbackAllowed("CLEANING")).toBe(false);
    expect(isTerminalPhase("ABORTED")).toBe(true);
    expect(shouldPollProgress("RUNNING")).toBe(true);
    expect(shouldPollProgress("PAUSED")).toBe(true);
    expect(shouldPollProgress("REWRITING")).toBe(false);

    expect(shouldPollDetail(jobDetail("j", { phase: "CLEANING" }))).toBe(true);
    expect(shouldPollDetail(jobDetail("j", { phase: "REWRITING" }))).toBe(true);
    expect(
      shouldPollDetail(
        jobDetail("j", { phase: "REWRITING", failedRewriteItemCount: 1 })
      )
    ).toBe(false);
    expect(
      shouldPollDetail(
        jobDetail("j", {
          phase: "REWRITING",
          error: { code: "SCAN_FAILED", message: "scan failed" },
        })
      )
    ).toBe(false);
    expect(shouldPollDetail(jobDetail("j", { phase: "COMPLETED" }))).toBe(false);
    expect(
      shouldPollDetail(
        jobDetail("j", {
          phase: "COMPLETED",
          activeLock: { activeJobName: "j", purpose: "CLEANUP_RETRY" },
        })
      )
    ).toBe(true);
  });

  it("derives cleanup card visibility and force-finalize eligibility", () => {
    expect(
      showCleanupCard(jobDetail("j", { phase: "COMPLETED", hasPendingCleanup: true }))
    ).toBe(true);
    expect(showCleanupCard(jobDetail("j", { phase: "COMPLETED" }))).toBe(false);
    expect(
      showCleanupCard(jobDetail("j", { phase: "CANCELLED", hasRetainedReferenced: true }))
    ).toBe(true);
    expect(
      showCleanupCard(
        jobDetail("j", {
          phase: "RUNNING",
          activeLock: { activeJobName: "j", purpose: "CLEANUP_RETRY" },
        })
      )
    ).toBe(true);

    expect(canForceFinalizeItem(itemDetail("i1", { oldAttachmentCleanupState: "CLEANUP_FAILED" }))).toBe(
      true
    );
    expect(canForceFinalizeItem(itemDetail("i1", { targetCleanupState: "FAILED" }))).toBe(true);
    expect(canForceFinalizeItem(itemDetail("i1"))).toBe(false);
  });

  it("allows single-record rollback only for REWRITTEN items in AWAITING_CONFIRM", () => {
    const confirming = jobDetail("j", { phase: "AWAITING_CONFIRM" });
    expect(rewriteItemCanRollback(confirming, rewriteItemDetail("r1"))).toBe(true);
    expect(
      rewriteItemCanRollback(confirming, rewriteItemDetail("r1", { state: "ROLLBACK_CONFLICT" }))
    ).toBe(false);
    expect(
      rewriteItemCanRollback(jobDetail("j", { phase: "CLEANING" }), rewriteItemDetail("r1"))
    ).toBe(false);
  });
});
