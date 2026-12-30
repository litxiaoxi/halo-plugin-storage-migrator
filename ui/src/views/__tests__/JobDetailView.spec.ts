import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { nextTick } from "vue";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { MigrationApiError } from "@/api/errors";
import {
  healthCheckResult,
  inactiveJob,
  itemDetail,
  jobDetail,
  progressSnapshot,
  rewriteItemDetail,
  rollbackWarningsResult,
} from "@/test/factories";
import { startRouter } from "@/test/router";
import { resetToastMock, toastMock } from "@/test/toast-mock";
import JobDetailView from "../JobDetailView.vue";

const api = vi.hoisted(() => ({
  getJob: vi.fn(),
  listJobItems: vi.fn(),
  listJobRewriteItems: vi.fn(),
  getProgress: vi.fn(),
  activeJob: vi.fn(),
  pauseJob: vi.fn(),
  resumeJob: vi.fn(),
  retryJob: vi.fn(),
  abandonJob: vi.fn(),
  cancelJob: vi.fn(),
  rewriteDecision: vi.fn(),
  excludeRewriteItem: vi.fn(),
  rollbackRewriteItem: vi.fn(),
  getRollbackWarnings: vi.fn(),
  rollbackJob: vi.fn(),
  rollbackResolve: vi.fn(),
  rollbackDisposition: vi.fn(),
  healthCheck: vi.fn(),
  healthCheckProgress: vi.fn(),
  confirmJob: vi.fn(),
  cleanupRetry: vi.fn(),
  forceFinalizeCleanupItem: vi.fn(),
  forceAbortJob: vi.fn(),
  getNetworkSpeed: vi.fn(),
}));

vi.mock("@/api/client", () => ({ storageMigratorApi: api }));
vi.mock("@halo-dev/components", () => import("@/test/halo-components"));

const mountedWrappers: VueWrapper[] = [];

async function mountDetail(name = "job-1") {
  const router = await startRouter(`/tools/storage-migrator/jobs/${name}`);
  const wrapper = mount(JobDetailView, { global: { plugins: [router] } });
  mountedWrappers.push(wrapper);
  await flushPromises();
  return { wrapper, router };
}

async function settle(times = 8) {
  for (let i = 0; i < times; i += 1) {
    await Promise.resolve();
  }
  await nextTick();
}

function byTestId(wrapper: VueWrapper, id: string) {
  return wrapper.find(`[data-testid='${id}']`);
}

function buttonByText(wrapper: VueWrapper, text: string, exact = true) {
  return wrapper
    .findAll("button")
    .find((button) =>
      exact
        ? button.text().trim() === text
        : button.text().replace(/\s+/g, "").includes(text)
    );
}

function isDisabled(wrapper: VueWrapper, id: string): boolean {
  return wrapper.find(`[data-testid='${id}']`).attributes("disabled") !== undefined;
}

function listPage<T>(items: T[], page = 1, size = 20, total = items.length) {
  const totalPages = total > 0 ? Math.ceil(total / size) : 0;
  return {
    page,
    size,
    total,
    items,
    first: page <= 1,
    last: page >= Math.max(1, totalPages),
    hasNext: page < totalPages,
    hasPrevious: page > 1,
    totalPages,
  };
}

describe("JobDetailView", () => {
  beforeEach(() => {
    for (const fn of Object.values(api)) {
      fn.mockReset();
    }
    api.activeJob.mockResolvedValue(inactiveJob());
    api.listJobItems.mockResolvedValue(listPage([], 1, 10, 0));
    api.listJobRewriteItems.mockResolvedValue(listPage([], 1, 10, 0));
    api.getProgress.mockResolvedValue({ available: false, phase: "RUNNING" });
    api.healthCheckProgress.mockResolvedValue({
      available: false,
      running: false,
      processed: 0,
      total: 0,
    });
    api.getNetworkSpeed.mockResolvedValue({
      available: true,
      uploadBytesPerSecond: 1024,
      downloadBytesPerSecond: 2048,
      sampledAt: "2026-12-28T10:00:00Z",
    });
    resetToastMock();
  });

  afterEach(() => {
    while (mountedWrappers.length > 0) {
      mountedWrappers.pop()?.unmount();
    }
    vi.useRealTimers();
  });

  it("renders summary, audit fields, lock state and sections", async () => {
    const detail = jobDetail("job-1", {
      phase: "AWAITING_CONFIRM",
      rewriteReferences: true,
      confirmedBy: "admin",
      activeLock: {
        activeJobName: "job-1",
        purpose: "MIGRATION",
        createdAt: "2026-12-25T10:00:00Z",
        createdBy: "admin",
      },
      items: [itemDetail("item-1")],
      rewriteItems: [rewriteItemDetail("r1")],
      sameLineageLiveAttachments: [
        {
          attachmentName: "att-older",
          lineage: "lineage-1",
          policyName: "local-policy",
          permalink: "/upload/older.png",
          reason: "未被选中",
        },
      ],
    });
    api.getJob.mockResolvedValue(detail);

    const { wrapper } = await mountDetail();

    expect(api.getJob).toHaveBeenCalledWith("job-1", { includeLists: false });
    expect(wrapper.text()).toContain("任务详情：job-1");
    expect(wrapper.text()).toContain("待确认");
    expect(byTestId(wrapper, "network-speed").exists()).toBe(false);
    expect(wrapper.text()).toContain("持有全局锁（迁移任务）");
    expect(wrapper.text()).toContain("local-policy → cdn-policy");
    expect(wrapper.text()).toContain("改写链接引用");
    expect(wrapper.text()).toContain("附件 2");
    expect(wrapper.text()).toContain("创建者");
    expect(wrapper.text()).toContain("admin");
    expect(byTestId(wrapper, "job-confirm").exists()).toBe(true);
    expect(byTestId(wrapper, "job-rollback").exists()).toBe(true);
    expect(byTestId(wrapper, "post-rewrite-image-check-notice").text()).toContain("检查图片");
    expect(byTestId(wrapper, "post-rewrite-image-check-notice").text()).toContain("确认无误");
    expect(byTestId(wrapper, "job-cancel").exists()).toBe(false);
    expect(byTestId(wrapper, "progress-panel").exists()).toBe(false);
    expect(byTestId(wrapper, "rewrite-panel").exists()).toBe(true);
    expect(byTestId(wrapper, "detail-same-lineage").exists()).toBe(false);
    expect(wrapper.text()).not.toContain("同血统");
    expect(api.getProgress).not.toHaveBeenCalled();
  });

  it("polls progress every second, refreshes detail on phase change and stops polling at terminal", async () => {
    api.getJob
      .mockResolvedValueOnce(
        jobDetail("job-1", {
          phase: "RUNNING",
          attachmentCount: 4,
          transferredCount: 2,
          totalBytes: 409600,
          transferredBytes: 204800,
          items: [itemDetail("item-1", { uploadState: "UPLOADING" })],
        })
      )
      .mockResolvedValueOnce(jobDetail("job-1", { phase: "REWRITING" }))
      .mockResolvedValue(jobDetail("job-1", { phase: "COMPLETED" }));
    api.getProgress
      .mockResolvedValueOnce(progressSnapshot())
      .mockResolvedValueOnce(progressSnapshot({ phase: "REWRITING", available: false }));
    api.listJobItems.mockResolvedValue(
      listPage([itemDetail("item-1", { uploadState: "UPLOADING" })], 1, 10, 1)
    );

    vi.useFakeTimers();
    const router = await startRouter("/tools/storage-migrator/jobs/job-1");
    const wrapper = mount(JobDetailView, { global: { plugins: [router] } });
    mountedWrappers.push(wrapper);
    await settle();

    expect(api.getProgress).toHaveBeenCalledTimes(1);
    expect(byTestId(wrapper, "progress-panel").exists()).toBe(true);
    expect(byTestId(wrapper, "network-speed").exists()).toBe(true);
    expect(byTestId(wrapper, "network-speed-upload").text()).toContain("1.00 KB/s");
    expect(byTestId(wrapper, "network-speed-download").text()).toContain("2.00 KB/s");
    expect(byTestId(wrapper, "progress-bytes-label").text()).toContain("200 KB");
    expect(byTestId(wrapper, "progress-bytes-label").text()).toContain("50.0%");
    expect(wrapper.text()).toContain("2.00 MB/s");
    expect(wrapper.text()).toContain("预计剩余 25 秒");
    expect(wrapper.text()).toContain("当前速度 1.00 MB/s");

    await vi.advanceTimersByTimeAsync(1000);
    await settle();

    expect(api.getProgress).toHaveBeenCalledTimes(2);
    expect(api.getJob).toHaveBeenCalledTimes(2);
    expect(wrapper.text()).toContain("改写中");
    expect(byTestId(wrapper, "progress-panel").exists()).toBe(false);
    expect(byTestId(wrapper, "network-speed").exists()).toBe(false);
    expect(wrapper.text()).not.toContain("MB/s");

    await vi.advanceTimersByTimeAsync(2000);
    await settle();
    expect(api.getJob).toHaveBeenCalledTimes(3);
    expect(wrapper.text()).toContain("已完成");

    const jobCallsAfterTerminal = api.getJob.mock.calls.length;
    await vi.advanceTimersByTimeAsync(6000);
    await settle();
    expect(api.getProgress).toHaveBeenCalledTimes(2);
    expect(api.getJob.mock.calls.length).toBe(jobCallsAfterTerminal);
  });

  it("refreshes item lists on background detail polls so item-level states stay fresh", async () => {
    api.getJob.mockResolvedValue(jobDetail("job-1", { phase: "RUNNING" }));

    vi.useFakeTimers();
    const router = await startRouter("/tools/storage-migrator/jobs/job-1");
    const wrapper = mount(JobDetailView, { global: { plugins: [router] } });
    mountedWrappers.push(wrapper);
    await settle();

    expect(api.listJobItems).toHaveBeenCalledTimes(1);
    const itemsCalls = api.listJobItems.mock.calls.length;

    await vi.advanceTimersByTimeAsync(2000);
    await settle();

    expect(api.getJob).toHaveBeenCalledTimes(2);
    expect(api.listJobItems).toHaveBeenCalledTimes(itemsCalls + 1);
  });

  it("shows paused progress with zero speed, disables retry with hint, and falls back when unavailable", async () => {
    const pausedItem = itemDetail("item-1", {
      uploadState: "FAILED",
      error: { code: "UPLOAD_FAILED", message: "上传超时" },
    });
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "PAUSED",
        failedCount: 1,
        items: [pausedItem],
      })
    );
    api.listJobItems.mockResolvedValue(listPage([pausedItem], 1, 10, 1));
    api.getProgress.mockResolvedValue(
      progressSnapshot({ phase: "PAUSED", paused: true, speedBytesPerSecond: 999999 })
    );

    const { wrapper } = await mountDetail();

    expect(byTestId(wrapper, "progress-panel").text()).toContain("已暂停 · 速度 0 B/s");
    expect(wrapper.text()).toContain("已暂停，请先继续任务后再重试");
    expect(isDisabled(wrapper, "item-retry-item-1")).toBe(true);
    expect(byTestId(wrapper, "item-abandon-item-1").exists()).toBe(true);
    expect(wrapper.text()).toContain("UPLOAD_FAILED");
    expect(wrapper.text()).toContain("上传超时");
    expect(byTestId(wrapper, "job-resume").exists()).toBe(true);
    expect(byTestId(wrapper, "job-cancel").exists()).toBe(true);
    expect(byTestId(wrapper, "job-rollback").exists()).toBe(false);
    expect(byTestId(wrapper, "gate-notice").text()).toContain("还有 1 个失败文件待处理");
  });

  it("hides speed and shows fallback note when progress is unavailable", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "PAUSED",
        attachmentCount: 3,
        transferredCount: 1,
        failedCount: 1,
        abandonedCount: 1,
      })
    );
    api.getProgress.mockResolvedValue({ available: false, phase: "PAUSED" });

    const { wrapper } = await mountDetail();

    expect(byTestId(wrapper, "progress-fallback-note").exists()).toBe(true);
    expect(byTestId(wrapper, "progress-speed").exists()).toBe(false);
    expect(wrapper.text()).not.toContain("聚合网速");
  });

  it("retries, abandons and force-finalizes failed items with mocked API calls", async () => {
    const failedItem = itemDetail("item-1", {
      uploadState: "FAILED",
      targetCleanupState: "FAILED",
      targetCleanupError: "目标策略删除超时",
      oldAttachmentCleanupState: "CLEANUP_FAILED",
      oldAttachmentCleanupError: "旧策略 handler 缺失",
      error: { code: "UPLOAD_FAILED", message: "上传失败" },
    });
    const baseFor = (name: string) =>
      jobDetail(name, { phase: "PARTIALLY_FAILED", failedCount: 1, items: [failedItem] });
    const base = baseFor("job-1");
    api.getJob.mockResolvedValue(base);
    api.listJobItems.mockResolvedValue(listPage([failedItem], 1, 10, 1));
    api.retryJob.mockResolvedValue(jobDetail("job-1", { phase: "RUNNING", failedCount: 0 }));
    api.abandonJob.mockResolvedValue(jobDetail("job-1", { abandonedCount: 1, items: [] }));
    api.forceFinalizeCleanupItem.mockResolvedValue(
      jobDetail("job-1", {
        items: [itemDetail("item-1", { oldAttachmentCleanupState: "FORCE_REMOVED" })],
      })
    );

    const { wrapper } = await mountDetail();

    expect(wrapper.text()).toContain("目标策略删除超时");
    expect(wrapper.text()).toContain("旧策略 handler 缺失");

    await byTestId(wrapper, "item-retry-item-1").trigger("click");
    await flushPromises();
    expect(api.retryJob).toHaveBeenCalledWith("job-1", { itemName: "item-1" });
    expect(toastMock.success).toHaveBeenCalled();

    // Re-mock for the abandon confirmation modal.
    api.getJob.mockResolvedValue(baseFor("job-2"));
    const second = await mountDetail("job-2");
    await second.wrapper.find("[data-testid='item-abandon-item-1']").trigger("click");
    await flushPromises();
    const checkbox = second.wrapper.find("input[type='checkbox']");
    await checkbox.setValue(true);
    const confirmButton = buttonByText(second.wrapper, "放弃转存");
    expect(confirmButton).toBeTruthy();
    await confirmButton!.trigger("click");
    await flushPromises();
    expect(api.abandonJob).toHaveBeenCalledWith("job-2", { itemNames: ["item-1"] });

    // Force-finalize modal requires target, confirm and reason.
    api.getJob.mockResolvedValue(baseFor("job-3"));
    const third = await mountDetail("job-3");
    await third.wrapper.find("[data-testid='item-force-finalize-item-1']").trigger("click");
    await flushPromises();
    expect(byTestId(third.wrapper, "force-finalize-modal").exists()).toBe(true);
    expect(isDisabled(third.wrapper, "force-finalize-submit")).toBe(true);
    await byTestId(third.wrapper, "force-finalize-target-NEW_ATTACHMENT").setValue(true);
    await byTestId(third.wrapper, "force-finalize-confirm").setValue(true);
    await byTestId(third.wrapper, "force-finalize-reason").setValue("记录卡死 Terminating");
    expect(isDisabled(third.wrapper, "force-finalize-submit")).toBe(false);
    expect(third.wrapper.text()).toContain("存储对象可能残留");
    await byTestId(third.wrapper, "force-finalize-submit").trigger("click");
    await flushPromises();
    expect(api.forceFinalizeCleanupItem).toHaveBeenCalledWith("job-3", "item-1", {
      confirm: true,
      reason: "记录卡死 Terminating",
      target: "NEW_ATTACHMENT",
    });
  });

  it("retries and abandons all failed items with a single request", async () => {
    const failedItems = [
      itemDetail("item-1", { uploadState: "FAILED" }),
      itemDetail("item-2", { uploadState: "FAILED" }),
    ];
    const base = jobDetail("job-1", {
      phase: "PARTIALLY_FAILED",
      failedCount: 2,
      items: failedItems,
    });
    api.getJob.mockResolvedValue(base);
    api.listJobItems.mockResolvedValue(listPage(failedItems, 1, 10, 2));
    api.retryJob.mockResolvedValue(jobDetail("job-1", { phase: "RUNNING", failedCount: 0 }));
    api.abandonJob.mockResolvedValue(jobDetail("job-1", { abandonedCount: 2, items: [] }));

    const first = await mountDetail();
    await byTestId(first.wrapper, "retry-all-failed").trigger("click");
    await flushPromises();
    expect(api.retryJob).toHaveBeenCalledWith("job-1", {});
    expect(toastMock.success).toHaveBeenCalled();

    api.getJob.mockResolvedValue(
      jobDetail("job-2", { phase: "PARTIALLY_FAILED", failedCount: 2, items: failedItems })
    );
    const second = await mountDetail("job-2");
    await byTestId(second.wrapper, "abandon-all-failed").trigger("click");
    await flushPromises();
    expect(second.wrapper.text()).toContain("全部放弃转存（2 个失败文件）");
    await second.wrapper.find("input[type='checkbox']").setValue(true);
    const confirmButton = buttonByText(second.wrapper, "确认全部放弃");
    expect(confirmButton).toBeTruthy();
    await confirmButton!.trigger("click");
    await flushPromises();
    expect(api.abandonJob).toHaveBeenCalledWith("job-2", {});
  });

  it("cancels only after explicit disposition choice and hides cancel in REWRITING", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "RUNNING",
        transferredCount: 1,
        items: [itemDetail("item-1")],
      })
    );
    api.cancelJob.mockResolvedValue(
      jobDetail("job-1", { phase: "CANCELLING", newAttachmentDisposition: "DELETE_NEW" })
    );

    const { wrapper } = await mountDetail();
    expect(byTestId(wrapper, "job-cancel").exists()).toBe(true);
    await byTestId(wrapper, "job-cancel").trigger("click");
    await flushPromises();

    expect(byTestId(wrapper, "cancel-modal").text()).toContain("不改写任何非本插件自有的扩展记录");
    expect(byTestId(wrapper, "cancel-modal").text()).toContain("旧附件与源存储对象全部保留");
    expect(byTestId(wrapper, "cancel-modal").text()).toContain("任务结束前不能新建迁移任务");
    expect(isDisabled(wrapper, "cancel-submit")).toBe(true);

    await byTestId(wrapper, "cancel-disposition-DELETE_NEW").setValue(true);
    expect(isDisabled(wrapper, "cancel-submit")).toBe(false);
    await byTestId(wrapper, "cancel-submit").trigger("click");
    await flushPromises();
    expect(api.cancelJob).toHaveBeenCalledWith("job-1", {
      newAttachmentDisposition: "DELETE_NEW",
    });
    expect(wrapper.text()).toContain("取消中");
    expect(byTestId(wrapper, "cancel-modal").exists()).toBe(false);

    api.getJob.mockResolvedValue(jobDetail("job-2", { phase: "REWRITING" }));
    const rewriting = await mountDetail("job-2");
    expect(byTestId(rewriting.wrapper, "job-cancel").exists()).toBe(false);
    expect(byTestId(rewriting.wrapper, "job-rollback").exists()).toBe(false);
  });

  it("asks for the rewrite decision after transfer completes and shows rollback only after rewriting", async () => {
    const pending = jobDetail("job-decide", {
      phase: "AWAITING_REWRITE_DECISION",
      rewriteReferences: null,
      items: [itemDetail("item-1")],
    });
    api.getJob.mockResolvedValue(pending);
    api.rewriteDecision.mockResolvedValue(
      jobDetail("job-decide", { phase: "REWRITING", rewriteReferences: true })
    );

    const { wrapper } = await mountDetail("job-decide");

    expect(wrapper.text()).toContain("待选择是否改写");
    expect(byTestId(wrapper, "rewrite-decision-panel").exists()).toBe(true);
    expect(byTestId(wrapper, "job-rollback").exists()).toBe(false);
    expect(isDisabled(wrapper, "rewrite-decision-submit")).toBe(true);

    await byTestId(wrapper, "rewrite-decision-REWRITE").setValue(true);
    expect(isDisabled(wrapper, "rewrite-decision-submit")).toBe(false);
    await byTestId(wrapper, "rewrite-decision-submit").trigger("click");
    await flushPromises();

    expect(api.rewriteDecision).toHaveBeenCalledWith("job-decide", {
      rewriteReferences: true,
    });
    expect(wrapper.text()).toContain("改写中");
    expect(byTestId(wrapper, "rewrite-decision-panel").exists()).toBe(false);
    expect(byTestId(wrapper, "job-rollback").exists()).toBe(false);
  });

  it("submits a no-rewrite decision and enables rollback once in AWAITING_CONFIRM", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-skip", {
        phase: "AWAITING_REWRITE_DECISION",
        rewriteReferences: null,
        items: [itemDetail("item-1")],
      })
    );
    api.rewriteDecision.mockResolvedValue(
      jobDetail("job-skip", { phase: "AWAITING_CONFIRM", rewriteReferences: false })
    );

    const { wrapper } = await mountDetail("job-skip");
    await byTestId(wrapper, "rewrite-decision-SKIP").setValue(true);
    await byTestId(wrapper, "rewrite-decision-submit").trigger("click");
    expect(api.rewriteDecision).not.toHaveBeenCalled();
    expect(byTestId(wrapper, "rewrite-skip-confirm-modal").exists()).toBe(true);
    await byTestId(wrapper, "rewrite-skip-confirm-submit").trigger("click");
    await flushPromises();

    expect(api.rewriteDecision).toHaveBeenCalledWith("job-skip", {
      rewriteReferences: false,
    });
    expect(byTestId(wrapper, "job-confirm").exists()).toBe(true);
    expect(byTestId(wrapper, "job-rollback").exists()).toBe(true);
    expect(byTestId(wrapper, "post-rewrite-image-check-notice").exists()).toBe(false);
  });

  it("reminds users to check site images after rewrite and in the confirm modal", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "AWAITING_CONFIRM",
        rewriteReferences: true,
        items: [itemDetail("item-1")],
      })
    );
    api.healthCheck.mockResolvedValue(healthCheckResult());

    const { wrapper } = await mountDetail();
    const notice = byTestId(wrapper, "post-rewrite-image-check-notice");
    expect(notice.exists()).toBe(true);
    expect(notice.text()).toContain("检查图片");
    expect(notice.text()).toContain("确认无误");

    await byTestId(wrapper, "job-confirm").trigger("click");
    await flushPromises();
    const modalNotice = byTestId(wrapper, "confirm-image-check-notice");
    expect(modalNotice.exists()).toBe(true);
    expect(modalNotice.text()).toContain("图片是否可以正常访问");
    expect(modalNotice.text()).toContain("确认无误");
  });

  it("shows live health check progress while opening and confirming", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "AWAITING_CONFIRM",
        rewriteReferences: true,
        items: [itemDetail("item-1")],
      })
    );
    let resolveHealth!: (value: ReturnType<typeof healthCheckResult>) => void;
    api.healthCheck.mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveHealth = resolve;
        })
    );
    api.healthCheckProgress
      .mockResolvedValueOnce({
        available: true,
        running: true,
        stage: "CHECKING_NEW_ATTACHMENTS",
        stageLabel: "校验新附件记录与链接",
        processed: 3,
        total: 10,
        percent: 30,
      })
      .mockResolvedValueOnce({
        available: true,
        running: true,
        stage: "SAVING_RESULTS",
        stageLabel: "保存校验结果",
        processed: 1,
        total: 2,
      });

    const { wrapper } = await mountDetail();
    await byTestId(wrapper, "job-confirm").trigger("click");
    await flushPromises();

    expect(api.healthCheck).toHaveBeenCalledWith("job-1");
    expect(api.healthCheckProgress).toHaveBeenCalledWith("job-1");
    expect(byTestId(wrapper, "confirm-checking").text()).toContain("正在执行健康校验");
    expect(byTestId(wrapper, "confirm-progress-stage").text()).toBe("校验新附件记录与链接");
    expect(byTestId(wrapper, "confirm-progress-count").text()).toBe("3 / 10");
    expect(byTestId(wrapper, "confirm-progress-bar").attributes("aria-valuenow")).toBe("30");

    resolveHealth(healthCheckResult());
    await flushPromises();
    expect(byTestId(wrapper, "confirm-checking").exists()).toBe(false);

    await byTestId(wrapper, "confirm-disposition-KEEP_OLD").setValue(true);
    let resolveConfirm!: (value: ReturnType<typeof jobDetail>) => void;
    api.confirmJob.mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveConfirm = resolve;
        })
    );
    await byTestId(wrapper, "confirm-submit").trigger("click");
    await flushPromises();

    expect(byTestId(wrapper, "confirm-checking").text()).toContain("正在重新校验并确认");
    expect(byTestId(wrapper, "confirm-progress-stage").text()).toBe("保存校验结果");
    expect(byTestId(wrapper, "confirm-progress-count").text()).toBe("1 / 2");

    resolveConfirm(jobDetail("job-1", { phase: "COMPLETED" }));
    await flushPromises();
    expect(byTestId(wrapper, "confirm-modal").exists()).toBe(false);
  });

  it("ignores a stale health check after closing and reopening the confirm modal", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "AWAITING_CONFIRM",
        rewriteReferences: true,
        items: [itemDetail("item-1")],
      })
    );
    const resolvers: Array<(value: ReturnType<typeof healthCheckResult>) => void> = [];
    api.healthCheck.mockImplementation(
      () =>
        new Promise((resolve) => {
          resolvers.push(resolve);
        })
    );

    const { wrapper } = await mountDetail();
    await byTestId(wrapper, "job-confirm").trigger("click");
    await flushPromises();
    expect(byTestId(wrapper, "confirm-checking").exists()).toBe(true);

    await buttonByText(wrapper, "暂不确认")!.trigger("click");
    await flushPromises();
    expect(byTestId(wrapper, "confirm-modal").exists()).toBe(false);
    expect(byTestId(wrapper, "confirm-checking").exists()).toBe(false);

    await byTestId(wrapper, "job-confirm").trigger("click");
    await flushPromises();
    expect(api.healthCheck).toHaveBeenCalledTimes(2);
    expect(byTestId(wrapper, "confirm-checking").exists()).toBe(true);

    resolvers[0]!(
      healthCheckResult({
        passed: false,
        failures: [
          {
            itemName: "item-1",
            attachmentName: "att-item-1",
            code: "NEW_URL_UNREACHABLE",
            reason: "404 Not Found",
          },
        ],
      })
    );
    await flushPromises();
    expect(byTestId(wrapper, "confirm-checking").exists()).toBe(true);
    expect(byTestId(wrapper, "health-failures").exists()).toBe(false);

    resolvers[1]!(healthCheckResult());
    await flushPromises();
    expect(byTestId(wrapper, "confirm-checking").exists()).toBe(false);
    expect(byTestId(wrapper, "health-passed-tag").exists()).toBe(true);
  });

  it("blocks confirm on health check failures and requires acks before confirming", async () => {
    const base = jobDetail("job-1", {
      phase: "AWAITING_CONFIRM",
      rewriteReferences: false,
      items: [itemDetail("item-1")],
    });
    api.getJob.mockResolvedValue(base);
    api.healthCheck.mockResolvedValueOnce(
      healthCheckResult({
        passed: false,
        failures: [
          {
            itemName: "item-1",
            attachmentName: "att-item-1",
            code: "NEW_URL_UNREACHABLE",
            reason: "404 Not Found",
          },
        ],
      })
    );

    const first = await mountDetail();
    await byTestId(first.wrapper, "job-confirm").trigger("click");
    await flushPromises();
    expect(api.healthCheck).toHaveBeenCalledWith("job-1");
    expect(byTestId(first.wrapper, "health-failures").text()).toContain("NEW_URL_UNREACHABLE");
    expect(isDisabled(first.wrapper, "confirm-submit")).toBe(true);
    expect(first.wrapper.find("input[value='DELETE_OLD']").attributes("disabled")).toBeDefined();

    // Success path with unverifiable item + old links break ack.
    const job2 = jobDetail("job-2", {
      ...base,
      name: "job-2",
    });
    api.getJob.mockResolvedValue(job2);
    api.healthCheck.mockResolvedValueOnce(
      healthCheckResult({
        unverifiable: [
          {
            itemName: "item-1",
            attachmentName: "att-item-1",
            code: "NEW_URL_UNVERIFIABLE",
            reason: "503 Service Unavailable",
          },
        ],
        warnings: [
          {
            kind: "RESIDUAL_REFERENCE",
            message: "记录仍引用旧附件 URL",
            record: {
              group: "content.halo.run",
              version: "v1alpha1",
              kind: "Comment",
              name: "comment-1",
            },
            fields: ["/spec/content"],
          },
          { kind: "SCAN_SCOPE", message: "扫描范围说明" },
        ],
        cleanupPreview: {
          estimatedDelete: ["att-item-1"],
          estimatedRetainReferenced: ["att-item-2"],
          estimatedRetainSharedObject: [],
          estimatedPolicyMissing: [],
          scanScopeNote: "扫描范围边界说明",
        },
      })
    );
    api.confirmJob.mockResolvedValue(
      jobDetail("job-2", { phase: "CLEANING", oldAttachmentDisposition: "DELETE_OLD" })
    );

    const second = await mountDetail("job-2");
    await byTestId(second.wrapper, "job-confirm").trigger("click");
    await flushPromises();
    expect(byTestId(second.wrapper, "residual-references").text()).toContain("comment-1");
    expect(byTestId(second.wrapper, "cleanup-preview").text()).toContain("预计删除旧附件");
    expect(byTestId(second.wrapper, "cleanup-preview").text()).toContain("扫描范围边界说明");

    await byTestId(second.wrapper, "confirm-disposition-DELETE_OLD").setValue(true);
    expect(byTestId(second.wrapper, "old-links-break-warning").exists()).toBe(true);
    expect(isDisabled(second.wrapper, "confirm-submit")).toBe(true);

    await byTestId(second.wrapper, "ack-unverifiable").setValue(true);
    expect(isDisabled(second.wrapper, "confirm-submit")).toBe(true);
    await byTestId(second.wrapper, "ack-old-links-break").setValue(true);
    expect(isDisabled(second.wrapper, "confirm-submit")).toBe(false);

    await byTestId(second.wrapper, "confirm-submit").trigger("click");
    await flushPromises();
    expect(api.confirmJob).toHaveBeenCalledWith("job-2", {
      oldAttachmentDisposition: "DELETE_OLD",
      acknowledgeOldLinksWillBreak: true,
      acknowledgeUnverifiableHealth: true,
    });
    expect(second.wrapper.text()).toContain("清理旧附件中");
  });

  it("disables confirm while ROLLBACK_CONFLICT items exist", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "AWAITING_CONFIRM",
        rollbackConflictCount: 1,
        rewriteItems: [rewriteItemDetail("r1", { state: "ROLLBACK_CONFLICT" })],
      })
    );
    const { wrapper } = await mountDetail();
    expect(isDisabled(wrapper, "job-confirm")).toBe(true);
    expect(byTestId(wrapper, "confirm-conflict-notice").text()).toContain("1 条回滚冲突改写项");
  });

  it("supports rewrite item retry, exclude, single rollback and conflict resolution", async () => {
    const failedRewrite = rewriteItemDetail("r1", {
      state: "FAILED",
      error: { code: "UPDATE_CONFLICT", message: "乐观锁冲突" },
    });
    const writingRewrite = rewriteItemDetail("r2", { state: "WRITING" });
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "REWRITING",
        rewriteItems: [failedRewrite, writingRewrite],
      })
    );
    api.listJobRewriteItems.mockResolvedValue(
      listPage([failedRewrite, writingRewrite], 1, 10, 2)
    );
    api.retryJob.mockResolvedValue(
      jobDetail("job-1", { phase: "REWRITING", rewriteItems: [rewriteItemDetail("r1")] })
    );
    api.excludeRewriteItem.mockResolvedValue(
      jobDetail("job-1", {
        phase: "REWRITING",
        rewriteItems: [rewriteItemDetail("r1", { state: "EXCLUDED" })],
      })
    );

    const first = await mountDetail();
    expect(first.wrapper.text()).toContain("content.halo.run/v1alpha1/Post");
    expect(byTestId(first.wrapper, "rewrite-writing-hint").exists()).toBe(true);
    expect(byTestId(first.wrapper, "rewrite-editor-link").attributes("href")).toBe(
      "/console/posts/editor?name=post-1"
    );
    await byTestId(first.wrapper, "rewrite-retry-r1").trigger("click");
    await flushPromises();
    expect(api.retryJob).toHaveBeenCalledWith("job-1", { rewriteItemName: "r1" });

    const failedOnly = rewriteItemDetail("r1", { state: "FAILED" });
    api.getJob.mockResolvedValue(
      jobDetail("job-2", {
        phase: "REWRITING",
        rewriteItems: [failedOnly],
      })
    );
    api.listJobRewriteItems.mockResolvedValue(listPage([failedOnly], 1, 10, 1));
    const second = await mountDetail("job-2");
    await byTestId(second.wrapper, "rewrite-exclude-r1").trigger("click");
    await flushPromises();
    expect(api.excludeRewriteItem).toHaveBeenCalledWith("job-2", "r1");

    // Single record rollback in AWAITING_CONFIRM.
    const rewrittenOnly = rewriteItemDetail("r1", { state: "REWRITTEN" });
    api.getJob.mockResolvedValue(
      jobDetail("job-3", {
        phase: "AWAITING_CONFIRM",
        rewriteItems: [rewrittenOnly],
      })
    );
    api.listJobRewriteItems.mockResolvedValue(listPage([rewrittenOnly], 1, 10, 1));
    api.rollbackRewriteItem.mockResolvedValue(
      rewriteItemDetail("r1", { state: "ROLLED_BACK" })
    );
    const third = await mountDetail("job-3");
    await byTestId(third.wrapper, "rewrite-rollback-r1").trigger("click");
    expect(third.wrapper.find("[data-testid='rewrite-rollback-confirm-modal']").exists()).toBe(true);
    expect(api.rollbackRewriteItem).not.toHaveBeenCalled();
    await byTestId(third.wrapper, "rewrite-rollback-confirm-submit").trigger("click");
    await flushPromises();
    expect(api.rollbackRewriteItem).toHaveBeenCalledWith("job-3", "r1", {});

    // Conflict resolution with no default choice.
    const conflictRewrite = rewriteItemDetail("r1", {
      state: "ROLLBACK_CONFLICT",
      conflict: {
        fields: [
          {
            path: "/spec/cover",
            reason: "MODIFIED",
            currentHash: "current-hash-1234567890",
            expectedHash: "expected-hash-9876543210",
          },
        ],
      },
    });
    api.getJob.mockResolvedValue(
      jobDetail("job-4", {
        phase: "ROLLBACK_AWAITING_CONFLICT",
        rollbackConflictCount: 1,
        rewriteItems: [conflictRewrite],
      })
    );
    api.listJobRewriteItems.mockResolvedValue(listPage([conflictRewrite], 1, 10, 1));
    api.rollbackResolve.mockResolvedValue(
      jobDetail("job-4", {
        phase: "ROLLBACK_AWAITING_CHOICE",
        newAttachmentDisposition: null,
        items: [itemDetail("item-1")],
      })
    );
    const fourth = await mountDetail("job-4");
    expect(byTestId(fourth.wrapper, "rewrite-conflict").exists()).toBe(true);
    expect(fourth.wrapper.text()).toContain("字段已被修改");
    expect(isDisabled(fourth.wrapper, "conflict-resolve-r1")).toBe(true);
    await byTestId(fourth.wrapper, "conflict-radio-OVERWRITE-r1").setValue(true);
    expect(isDisabled(fourth.wrapper, "conflict-resolve-r1")).toBe(false);
    await byTestId(fourth.wrapper, "conflict-resolve-r1").trigger("click");
    await flushPromises();
    expect(api.rollbackResolve).toHaveBeenCalledWith("job-4", {
      rewriteItemName: "r1",
      action: "OVERWRITE",
    });
    expect(byTestId(fourth.wrapper, "rollback-choice-panel").exists()).toBe(true);
  });

  it("runs rollback modal with warnings and rollback disposition choice", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "AWAITING_CONFIRM",
        items: [itemDetail("item-1")],
      })
    );
    api.listJobItems.mockResolvedValue(listPage([itemDetail("item-1")], 1, 10, 1));
    api.getRollbackWarnings.mockResolvedValue(rollbackWarningsResult());
    api.rollbackJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "ROLLBACK_AWAITING_CHOICE",
        items: [itemDetail("item-1")],
        rollbackStartedBy: "admin",
        rollbackStartedAt: "2026-12-25T10:20:00Z",
      })
    );
    api.rollbackDisposition.mockResolvedValue(
      jobDetail("job-1", {
        phase: "ROLLED_BACK",
        newAttachmentDisposition: "KEEP_NEW",
        rollbackDispositionBy: "admin",
        rollbackDispositionAt: "2026-12-25T10:21:00Z",
        items: [itemDetail("item-1")],
      })
    );

    const { wrapper } = await mountDetail();
    await byTestId(wrapper, "job-rollback").trigger("click");
    await flushPromises();
    expect(api.getRollbackWarnings).toHaveBeenCalledWith("job-1");
    expect(byTestId(wrapper, "rollback-warnings").text()).toContain("旧链接可能失效");
    expect(byTestId(wrapper, "rollback-warnings").text()).toContain("att-item-1");
    expect(isDisabled(wrapper, "rollback-submit")).toBe(true);

    await byTestId(wrapper, "rollback-confirm-check").setValue(true);
    await byTestId(wrapper, "rollback-submit").trigger("click");
    await flushPromises();
    expect(api.rollbackJob).toHaveBeenCalledWith("job-1");
    expect(byTestId(wrapper, "rollback-choice-panel").exists()).toBe(true);
    expect(wrapper.text()).toContain("本任务尚未结束");
    expect(byTestId(wrapper, "rollback-choice-panel").text()).toContain("att-item-1");
    expect(isDisabled(wrapper, "rollback-choice-submit")).toBe(true);

    await byTestId(wrapper, "rollback-choice-KEEP_NEW").setValue(true);
    await byTestId(wrapper, "rollback-choice-submit").trigger("click");
    await flushPromises();
    expect(api.rollbackDisposition).toHaveBeenCalledWith("job-1", {
      newAttachmentDisposition: "KEEP_NEW",
    });
    expect(byTestId(wrapper, "rolled-back-panel").text()).toContain("保留已转存附件");
  });

  it("supports cleanup retry, rescan with reason, force abort and terminal panels", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "COMPLETED",
        hasPendingCleanup: true,
        hasRetainedReferenced: true,
        oldAttachmentDisposition: "DELETE_OLD",
        oldAttachmentCleanupSummary: { CLEANUP_FAILED: 1 },
        items: [itemDetail("item-1", { oldAttachmentCleanupState: "CLEANUP_FAILED" })],
      })
    );
    api.cleanupRetry.mockResolvedValueOnce(
      jobDetail("job-1", {
        phase: "COMPLETED",
        hasPendingCleanup: true,
        hasRetainedReferenced: true,
        activeLock: {
          activeJobName: "job-1",
          purpose: "CLEANUP_RETRY",
          createdAt: "2026-12-25T10:30:00Z",
          createdBy: "admin",
        },
      })
    );
    api.cleanupRetry.mockResolvedValueOnce(
      jobDetail("job-1", {
        phase: "COMPLETED",
        hasPendingCleanup: false,
        hasRetainedReferenced: true,
        activeLock: {
          activeJobName: "job-1",
          purpose: "CLEANUP_RETRY",
          createdAt: "2026-12-25T10:31:00Z",
          createdBy: "admin",
        },
      })
    );

    const first = await mountDetail();
    expect(byTestId(first.wrapper, "cleanup-card").exists()).toBe(true);
    expect(byTestId(first.wrapper, "completed-panel").text()).toContain("旧附件清理失败 1");

    await byTestId(first.wrapper, "detail-cleanup-retry").trigger("click");
    await flushPromises();
    expect(api.cleanupRetry).toHaveBeenCalledWith("job-1", {});
    expect(byTestId(first.wrapper, "cleanup-retry-running").exists()).toBe(true);

    // Rescan requires admin confirmation and reason.
    api.getJob.mockResolvedValue(
      jobDetail("job-2", {
        phase: "COMPLETED",
        hasPendingCleanup: false,
        hasRetainedReferenced: true,
        activeLock: {
          activeJobName: "job-2",
          purpose: "CLEANUP_RETRY",
          createdAt: "2026-12-25T10:31:00Z",
          createdBy: "admin",
        },
      })
    );
    const second = await mountDetail("job-2");
    expect(isDisabled(second.wrapper, "detail-cleanup-rescan")).toBe(true);

    api.getJob.mockResolvedValue(
      jobDetail("job-3", {
        phase: "COMPLETED",
        hasRetainedReferenced: true,
      })
    );
    const third = await mountDetail("job-3");
    await byTestId(third.wrapper, "detail-cleanup-rescan").trigger("click");
    await flushPromises();
    await third.wrapper.find("input[type='checkbox']").setValue(true);
    const reasonInput = third.wrapper.find("textarea");
    await reasonInput.setValue("重新扫描确认零引用");
    const confirm = third.wrapper
      .findAll("button")
      .find(
        (button) =>
          button.text().trim() === "重新扫描并清理" && !button.attributes("data-testid")
      );
    expect(confirm).toBeTruthy();
    await confirm!.trigger("click");
    await flushPromises();
    expect(api.cleanupRetry).toHaveBeenCalledWith("job-3", {
      includeRetainedReferenced: true,
      confirm: true,
      reason: "重新扫描确认零引用",
    });

    // Force abort on non-terminal job.
    api.getJob.mockResolvedValue(jobDetail("job-4", { phase: "AWAITING_CONFIRM" }));
    api.forceAbortJob.mockResolvedValue(
      jobDetail("job-4", {
        phase: "ABORTED",
        abortedBy: "admin",
        abortedAt: "2026-12-25T10:40:00Z",
        abortReason: "长期卡在等待选择",
        abortedFromPhase: "AWAITING_CONFIRM",
      })
    );
    const fourth = await mountDetail("job-4");
    await byTestId(fourth.wrapper, "job-force-abort").trigger("click");
    await flushPromises();
    await fourth.wrapper.find("input[type='checkbox']").setValue(true);
    await fourth.wrapper.find("textarea").setValue("长期卡在等待选择");
    const abortConfirm = buttonByText(fourth.wrapper, "强制终止任务");
    expect(abortConfirm).toBeTruthy();
    await abortConfirm!.trigger("click");
    await flushPromises();
    expect(api.forceAbortJob).toHaveBeenCalledWith("job-4", {
      confirm: true,
      reason: "长期卡在等待选择",
    });
    expect(byTestId(fourth.wrapper, "aborted-panel").text()).toContain("admin");
    expect(byTestId(fourth.wrapper, "aborted-panel").text()).toContain("长期卡在等待选择");
    expect(byTestId(fourth.wrapper, "aborted-panel").text()).toContain("存储对象可能残留");
    expect(byTestId(fourth.wrapper, "job-confirm").exists()).toBe(false);
    expect(byTestId(fourth.wrapper, "job-rollback").exists()).toBe(false);
  });

  it("shows cancelled terminal semantics with disposition result", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "CANCELLED",
        cancelledBy: "admin",
        cancelledAt: "2026-12-25T10:40:00Z",
        cancelledFromPhase: "RUNNING",
        newAttachmentDisposition: "KEEP_NEW",
        transferredCount: 1,
        items: [itemDetail("item-1")],
      })
    );
    const { wrapper } = await mountDetail();
    expect(byTestId(wrapper, "cancelled-panel").text()).toContain(
      "未改写任何非本插件自有的扩展记录，旧附件全部保留"
    );
    expect(byTestId(wrapper, "cancelled-panel").text()).toContain("保留已经转存的附件");
    expect(byTestId(wrapper, "cancelled-cleanup-summary").text()).toContain("无需清理");
    expect(byTestId(wrapper, "job-confirm").exists()).toBe(false);
    expect(byTestId(wrapper, "job-rollback").exists()).toBe(false);
  });

  it("hides the failure gate notice and empty cleanup summary on terminal jobs", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "CANCELLED",
        failedCount: 1,
        transferredCount: 0,
        cancelledBy: "admin",
        cancelledAt: "2026-12-25T10:40:00Z",
        cancelledFromPhase: "RUNNING",
        newAttachmentDisposition: "KEEP_NEW",
        items: [itemDetail("item-1", { uploadState: "FAILED" })],
      })
    );
    const { wrapper } = await mountDetail();
    expect(byTestId(wrapper, "cancelled-panel").exists()).toBe(true);
    expect(byTestId(wrapper, "gate-notice").exists()).toBe(false);
    expect(byTestId(wrapper, "cancelled-cleanup-summary").exists()).toBe(false);
  });

  it("shows error state, supports retry and reloads when route changes", async () => {
    api.getJob.mockRejectedValueOnce(
      new MigrationApiError("迁移任务不存在或已被移除", {
        code: "migration.job.notFound",
        status: 404,
      })
    );
    const { wrapper, router } = await mountDetail("missing");
    expect(wrapper.text()).toContain("任务详情加载失败");
    expect(wrapper.text()).toContain("迁移任务不存在或已被移除");

    api.getJob.mockResolvedValueOnce(jobDetail("missing"));
    const retryButton = buttonByText(wrapper, "重试");
    expect(retryButton).toBeTruthy();
    await retryButton!.trigger("click");
    await flushPromises();
    expect(wrapper.text()).toContain("任务详情：missing");

    api.getJob.mockResolvedValue(jobDetail("job-2"));
    await router.push({ name: "StorageMigratorJobDetail", params: { name: "job-2" } });
    await flushPromises();
    expect(api.getJob).toHaveBeenLastCalledWith("job-2", { includeLists: false });
    expect(wrapper.text()).toContain("任务详情：job-2");
  });

  it("paginates items and rewrite items through server endpoints", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "AWAITING_CONFIRM",
        rewriteReferences: true,
        rewriteItemCount: 15,
        rewrittenCount: 15,
        rollbackConflictCount: 0,
        excludedRewriteCount: 0,
        oldAttachmentCleanupSummary: {},
        targetCleanupSummary: {},
        items: [],
        rewriteItems: [],
      })
    );
    api.listJobItems.mockResolvedValue(listPage([itemDetail("item-1")], 1, 20, 45));
    api.listJobRewriteItems.mockResolvedValue(
      listPage([rewriteItemDetail("r1")], 1, 20, 15)
    );

    const { wrapper } = await mountDetail();
    expect(api.listJobItems).toHaveBeenCalledWith("job-1", { page: 1, size: 10 });
    expect(api.listJobRewriteItems).toHaveBeenCalledWith("job-1", {
      page: 1,
      size: 10,
      state: undefined,
    });
    expect(byTestId(wrapper, "items-panel").text()).toContain("共 45 项");
    expect(wrapper.findAll("[data-testid='item-row']")).toHaveLength(1);
    expect(wrapper.findAll("[data-testid='rewrite-item']")).toHaveLength(1);

    const itemsPagination = byTestId(wrapper, "items-pagination").findComponent({
      name: "VPagination",
    });
    itemsPagination.vm.$emit("change", { page: 2, size: 10 });
    await flushPromises();
    expect(api.listJobItems).toHaveBeenLastCalledWith("job-1", { page: 2, size: 10 });

    await byTestId(wrapper, "rewrite-state-filter").setValue("ROLLBACK_CONFLICT");
    await flushPromises();
    expect(api.listJobRewriteItems).toHaveBeenLastCalledWith("job-1", {
      page: 1,
      size: 10,
      state: "ROLLBACK_CONFLICT",
    });
  });

  it("shows the status hero with a confirm action and collapses auxiliary panels", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "AWAITING_CONFIRM",
        rewriteReferences: true,
        rewriteItemCount: 1,
        rewrittenCount: 1,
        attachmentCount: 2,
        transferredCount: 2,
        items: [itemDetail("item-1")],
        rewriteItems: [rewriteItemDetail("r1")],
      })
    );
    api.healthCheck.mockResolvedValue(healthCheckResult());

    const { wrapper } = await mountDetail();

    expect(byTestId(wrapper, "job-status-hero").text()).toContain("链接改写已完成，等待你确认");
    expect(byTestId(wrapper, "status-eyebrow").text()).toContain("需要你操作");
    expect(byTestId(wrapper, "hero-primary-action").text()).toContain("确认无误");
    expect(byTestId(wrapper, "status-stats").text()).toContain("已改写记录");
    expect(byTestId(wrapper, "job-phase-stepper").findAll("[data-flow-state='action']")).toHaveLength(1);
    expect(byTestId(wrapper, "job-phase-stepper").find("[data-flow-step='confirm']").attributes("data-flow-state")).toBe("action");

    expect(byTestId(wrapper, "items-toggle").attributes("aria-expanded")).toBe("false");
    expect(byTestId(wrapper, "rewrite-toggle").attributes("aria-expanded")).toBe("false");
    expect(byTestId(wrapper, "rewrite-panel").exists()).toBe(true);

    await byTestId(wrapper, "rewrite-toggle").trigger("click");
    expect(byTestId(wrapper, "rewrite-toggle").attributes("aria-expanded")).toBe("true");

    await byTestId(wrapper, "hero-primary-action").trigger("click");
    await flushPromises();
    expect(api.healthCheck).toHaveBeenCalledWith("job-1");
    expect(byTestId(wrapper, "confirm-modal").exists()).toBe(true);
  });

  it("runs the hero resume action while paused and keeps items expanded", async () => {
    api.getJob.mockResolvedValue(
      jobDetail("job-1", { phase: "PAUSED", attachmentCount: 2, transferredCount: 1 })
    );
    api.resumeJob.mockResolvedValue(jobDetail("job-1", { phase: "RUNNING" }));

    const { wrapper } = await mountDetail();

    expect(byTestId(wrapper, "job-status-hero").text()).toContain("任务已暂停，等待你继续");
    expect(byTestId(wrapper, "items-toggle").attributes("aria-expanded")).toBe("true");
    await byTestId(wrapper, "hero-primary-action").trigger("click");
    await flushPromises();
    expect(api.resumeJob).toHaveBeenCalledWith("job-1");
  });

  it("focuses conflict rewrite items from the hero action", async () => {
    const conflict = rewriteItemDetail("r1", { state: "ROLLBACK_CONFLICT" });
    api.getJob.mockResolvedValue(
      jobDetail("job-1", {
        phase: "ROLLBACK_AWAITING_CONFLICT",
        rollbackConflictCount: 1,
        rewriteItems: [conflict],
      })
    );
    api.listJobRewriteItems.mockResolvedValue(listPage([conflict], 1, 10, 1));

    const { wrapper } = await mountDetail();
    expect(byTestId(wrapper, "job-status-hero").text()).toContain("回滚发现 1 条冲突");

    await byTestId(wrapper, "hero-primary-action").trigger("click");
    await flushPromises();
    expect(api.listJobRewriteItems).toHaveBeenLastCalledWith("job-1", {
      page: 1,
      size: 10,
      state: "ROLLBACK_CONFLICT",
    });
    expect(byTestId(wrapper, "rewrite-toggle").attributes("aria-expanded")).toBe("true");
  });
});
