import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { MigrationApiError } from "@/api/errors";
import type { JobSummary, ListResult } from "@/api/types";
import ReasonConfirmModal from "@/components/common/ReasonConfirmModal.vue";
import { job, jobDetail } from "@/test/factories";
import { startRouter } from "@/test/router";
import { resetToastMock, toastMock } from "@/test/toast-mock";
import JobListView from "../JobListView.vue";

const api = vi.hoisted(() => ({
  listJobs: vi.fn(),
  activeJob: vi.fn(),
  cleanupRetry: vi.fn(),
  forceAbortJob: vi.fn(),
}));

vi.mock("@/api/client", () => ({ storageMigratorApi: api }));
vi.mock("@halo-dev/components", () => import("@/test/halo-components"));

function listResult(items: JobSummary[], total = items.length): ListResult<JobSummary> {
  return {
    page: 1,
    size: 20,
    total,
    items,
    first: true,
    last: true,
    hasNext: false,
    hasPrevious: false,
    totalPages: total > 0 ? 1 : 0,
  };
}

function findButton(wrapper: VueWrapper, text: string) {
  return wrapper
    .findAll("button")
    .find((button) => button.text().replace(/\s+/g, "").includes(text));
}

async function mountList() {
  const router = await startRouter("/tools/storage-migrator");
  const wrapper = mount(JobListView, { global: { plugins: [router] } });
  await flushPromises();
  return { wrapper, router };
}

describe("JobListView", () => {
  beforeEach(() => {
    api.listJobs.mockReset();
    api.activeJob.mockReset();
    api.cleanupRetry.mockReset();
    api.forceAbortJob.mockReset();
    resetToastMock();
  });

  it("renders jobs, pins the active job on top and highlights it", async () => {
    const running = job("job-a", { phase: "RUNNING", creationTimestamp: "2026-12-23T10:00:00Z" });
    const paused = job("job-b", { phase: "PAUSED", creationTimestamp: "2026-12-24T10:00:00Z" });
    api.listJobs.mockResolvedValue(listResult([paused, running]));
    api.activeJob.mockResolvedValue({
      active: true,
      lock: {
        activeJobName: "job-a",
        purpose: "MIGRATION",
        createdBy: "admin",
        createdAt: "2026-12-25T10:00:00Z",
      },
      job: running,
    });

    const { wrapper } = await mountList();

    const rows = wrapper.findAll("[data-testid='job-row']");
    expect(rows).toHaveLength(2);
    expect(rows[0]!.attributes("data-job-name")).toBe("job-a");
    expect(rows[0]!.attributes("data-selected")).toBe("true");
    expect(rows[0]!.find("[data-testid='active-job-tag']").exists()).toBe(true);
    expect(rows[1]!.attributes("data-job-name")).toBe("job-b");

    const banner = wrapper.find("[data-testid='active-lock-banner']");
    expect(banner.exists()).toBe(true);
    expect(banner.text()).toContain("活动任务 job-a 当前处于「转存中」");
    expect(banner.text()).toContain("不能新建迁移任务");

    const createButton = wrapper.find("[data-testid='create-job-button']");
    expect(createButton.attributes("disabled")).toBeDefined();
  });

  it("shows waiting and in-progress indicators for phases", async () => {
    api.listJobs.mockResolvedValue(
      listResult([
        job("job-paused", { phase: "PAUSED" }),
        job("job-confirm", { phase: "AWAITING_CONFIRM" }),
        job("job-conflict", { phase: "ROLLBACK_AWAITING_CONFLICT" }),
        job("job-choice", { phase: "ROLLBACK_AWAITING_CHOICE" }),
        job("job-partial", { phase: "PARTIALLY_FAILED" }),
        job("job-cancelling", { phase: "CANCELLING" }),
        job("job-clean", { phase: "CANCEL_CLEANING" }),
      ])
    );
    api.activeJob.mockResolvedValue({ active: false });

    const { wrapper } = await mountList();

    const text = wrapper.text();
    expect(text).toContain("已暂停");
    expect(text).toContain("待确认");
    expect(text).toContain("待处理回滚冲突");
    expect(text).toContain("待选择已转存附件去留");
    expect(text).toContain("部分失败");
    expect(text).toContain("取消中");
    expect(text).toContain("取消清理中");
    expect(wrapper.findAll("[data-phase-marker]").length).toBeGreaterThanOrEqual(7);
    expect(wrapper.text()).toContain("等待处理");
    expect(wrapper.text()).toContain("进行中");
  });

  it("navigates to the active job from the lock banner", async () => {
    const running = job("job-a", { phase: "RUNNING" });
    api.listJobs.mockResolvedValue(listResult([running]));
    api.activeJob.mockResolvedValue({
      active: true,
      lock: { activeJobName: "job-a", purpose: "MIGRATION" },
      job: running,
    });
    const router = await startRouter("/tools/storage-migrator");
    const wrapper = mount(JobListView, { global: { plugins: [router] } });
    await flushPromises();

    await wrapper.find("[data-testid='open-active-job']").trigger("click");
    await flushPromises();
    expect(router.currentRoute.value.name).toBe("StorageMigratorJobDetail");
    expect(router.currentRoute.value.params.name).toBe("job-a");
  });

  it("disables cleanup entries while a lock is held and explains why", async () => {
    const terminal = job("job-done", {
      phase: "COMPLETED",
      hasPendingCleanup: true,
      hasRetainedReferenced: true,
    });
    api.listJobs.mockResolvedValue(listResult([terminal]));
    api.activeJob.mockResolvedValue({
      active: true,
      lock: { activeJobName: "job-done", purpose: "CLEANUP_RETRY", createdBy: "admin" },
      job: terminal,
    });

    const { wrapper } = await mountList();

    const retryButton = wrapper.find("[data-testid='cleanup-retry-job-done']");
    const rescanButton = wrapper.find("[data-testid='cleanup-rescan-job-done']");
    expect(retryButton.attributes("disabled")).toBeDefined();
    expect(retryButton.attributes("title")).toContain("暂不能重试清理");
    expect(rescanButton.attributes("disabled")).toBeDefined();
    expect(rescanButton.attributes("title")).toContain("暂不能重新扫描并清理");
    expect(wrapper.text()).toContain("清理重试");
    expect(wrapper.text()).toContain("临时持有全局锁");
  });

  it("triggers cleanup retry and rescan with administrator confirmation", async () => {
    const terminal = job("job-done", {
      phase: "COMPLETED",
      hasPendingCleanup: true,
      hasRetainedReferenced: true,
    });
    api.listJobs.mockResolvedValue(listResult([terminal]));
    api.activeJob.mockResolvedValue({ active: false });
    api.cleanupRetry.mockResolvedValue(jobDetail("job-done", { phase: "COMPLETED" }));

    const { wrapper } = await mountList();

    await wrapper.find("[data-testid='cleanup-retry-job-done']").trigger("click");
    await flushPromises();
    expect(api.cleanupRetry).toHaveBeenCalledWith("job-done", {});
    expect(toastMock.success).toHaveBeenCalled();

    await wrapper.find("[data-testid='cleanup-rescan-job-done']").trigger("click");
    await flushPromises();
    const modals = wrapper.findAllComponents(ReasonConfirmModal);
    const rescanModal = modals.find(
      (modal) => modal.props("title") === "重新扫描并清理"
    )!;
    expect(rescanModal.props("visible")).toBe(true);
    expect(rescanModal.props("riskText")).toContain("零引用");

    rescanModal.vm.$emit("confirm", { reason: "重新扫描并清理残留" });
    await flushPromises();
    expect(api.cleanupRetry).toHaveBeenLastCalledWith("job-done", {
      includeRetainedReferenced: true,
      confirm: true,
      reason: "重新扫描并清理残留",
    });
  });

  it("force aborts a non-terminal job with confirm and reason", async () => {
    const running = job("job-run", { phase: "RUNNING" });
    api.listJobs.mockResolvedValue(listResult([running]));
    api.activeJob.mockResolvedValue({ active: false });
    api.forceAbortJob.mockResolvedValue(jobDetail("job-run", { phase: "ABORTED" }));

    const { wrapper } = await mountList();

    const abortButton = wrapper.find("[data-testid='force-abort-job-run']");
    expect(abortButton.exists()).toBe(true);
    await abortButton.trigger("click");
    await flushPromises();

    const modal = wrapper
      .findAllComponents(ReasonConfirmModal)
      .find((component) => component.props("title") === "强制终止迁移任务")!;
    expect(modal.props("visible")).toBe(true);
    expect(modal.props("description")).toContain("job-run");
    expect(modal.props("riskText")).toContain("不会删除任何附件");

    modal.vm.$emit("confirm", { reason: "任务长时间无进展" });
    await flushPromises();

    expect(api.forceAbortJob).toHaveBeenCalledWith("job-run", {
      confirm: true,
      reason: "任务长时间无进展",
    });
    expect(toastMock.success).toHaveBeenCalledWith("已强制终止任务 job-run");
    expect(api.listJobs.mock.calls.length).toBeGreaterThanOrEqual(2);
  });

  it("shows force-abort errors inline when the request fails", async () => {
    const running = job("job-run", { phase: "RUNNING" });
    api.listJobs.mockResolvedValue(listResult([running]));
    api.activeJob.mockResolvedValue({ active: false });
    api.forceAbortJob.mockRejectedValue(
      new MigrationApiError("当前任务阶段不允许该操作", {
        code: "migration.job.invalidState",
        status: 409,
      })
    );

    const { wrapper } = await mountList();
    await wrapper.find("[data-testid='force-abort-job-run']").trigger("click");
    await flushPromises();

    const modal = wrapper
      .findAllComponents(ReasonConfirmModal)
      .find((component) => component.props("title") === "强制终止迁移任务")!;
    modal.vm.$emit("confirm", { reason: "失败测试" });
    await flushPromises();

    expect(modal.props("error")).toBe("当前任务阶段不允许该操作");
    expect(toastMock.error).toHaveBeenCalledWith("当前任务阶段不允许该操作");
  });

  it("shows empty state and navigates to the wizard", async () => {
    api.listJobs.mockResolvedValue(listResult([], 0));
    api.activeJob.mockResolvedValue({ active: false });
    const router = await startRouter("/tools/storage-migrator");
    const wrapper = mount(JobListView, { global: { plugins: [router] } });
    await flushPromises();

    expect(wrapper.text()).toContain("暂无迁移任务");
    await wrapper.find("[data-testid='create-job-button']").trigger("click");
    await flushPromises();
    expect(router.currentRoute.value.name).toBe("StorageMigratorNew");
  });

  it("shows error state with retry and recovers", async () => {
    api.listJobs.mockRejectedValueOnce(
      new MigrationApiError("任务列表加载失败", { code: "migration.internal", status: 500 })
    );
    api.activeJob.mockResolvedValue({ active: false });

    const { wrapper } = await mountList();
    expect(wrapper.text()).toContain("任务列表加载失败");
    expect(wrapper.text()).toContain("任务列表加载失败");

    api.listJobs.mockResolvedValueOnce(listResult([job("job-ok")]));
    const retryButton = findButton(wrapper, "重试")!;
    expect(retryButton).toBeTruthy();
    await retryButton.trigger("click");
    await flushPromises();
    expect(wrapper.text()).toContain("job-ok");
  });

  it("shows a warning when active job status fails to load", async () => {
    api.listJobs.mockResolvedValue(listResult([job("job-ok")]));
    api.activeJob.mockRejectedValue(
      new MigrationApiError("网络连接失败，请检查网络后重试", { code: "network.error" })
    );

    const { wrapper } = await mountList();
    expect(wrapper.text()).toContain("活动任务状态加载失败");
    expect(wrapper.text()).toContain("网络连接失败");
    expect(wrapper.text()).toContain("job-ok");
  });

  it("requests the selected page from the API", async () => {
    api.listJobs.mockResolvedValue(listResult([job("job-1")], 25));
    api.activeJob.mockResolvedValue({ active: false });

    const { wrapper } = await mountList();
    expect(api.listJobs).toHaveBeenCalledWith({ page: 1, size: 10 });

    const pagination = wrapper.findComponent({ name: "VPagination" });
    pagination.vm.$emit("change", { page: 2, size: 10 });
    await flushPromises();
    expect(api.listJobs).toHaveBeenLastCalledWith({ page: 2, size: 10 });
  });
});
