import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { MigrationApiError } from "@/api/errors";
import type {
  AttachmentSummary,
  ListResult,
  PrecheckRequest,
  PrecheckResponse,
  PreviewRequest,
} from "@/api/types";
import {
  attachment,
  jobDetail,
  policy,
  precheckResponse,
  previewResponse,
} from "@/test/factories";
import { startRouter } from "@/test/router";
import { resetToastMock, toastMock } from "@/test/toast-mock";
import JobNewWizardView from "../JobNewWizardView.vue";

const api = vi.hoisted(() => ({
  listPolicies: vi.fn(),
  listAttachmentGroups: vi.fn(),
  listAttachments: vi.fn(),
  attachmentReferenceStats: vi.fn(),
  precheck: vi.fn(),
  preview: vi.fn(),
  createSelection: vi.fn(),
  appendSelectionNames: vi.fn(),
  finalizeSelection: vi.fn(),
  createAnalysis: vi.fn(),
  getAnalysis: vi.fn(),
  cancelAnalysis: vi.fn(),
  getPrecheckPage: vi.fn(),
  getPreviewRecordPage: vi.fn(),
  getImpactPage: vi.fn(),
  getPreviewErrorPage: vi.fn(),
  getPreviewSummary: vi.fn(),
  createJob: vi.fn(),
}));

vi.mock("@/api/client", () => ({ storageMigratorApi: api }));
vi.mock("@halo-dev/components", () => import("@/test/halo-components"));

const POLICIES = [
  policy(),
  policy({
    name: "cdn-policy",
    displayName: "对象存储",
    templateName: "s3",
    configMapName: "cdn-policy-config",
    validatorSource: "INFERRED",
    hasRestrictions: true,
    constraints: { maxFileSize: 1048576, allowedFileTypes: ["IMAGE"] },
  }),
];

function attachmentsResult(
  items: AttachmentSummary[],
  total = items.length
): ListResult<AttachmentSummary> {
  return {
    page: 1,
    size: 10,
    total,
    items,
    first: true,
    last: true,
    hasNext: false,
    hasPrevious: false,
    totalPages: total > 0 ? 1 : 0,
  };
}

function defaultPrecheck(body: PrecheckRequest): PrecheckResponse {
  const items = body.attachmentNames.map((name) => ({
    attachmentName: name,
    displayName: `${name}.png`,
    result: "COMPATIBLE" as const,
    reasons: [],
  }));
  return precheckResponse({
    sourcePolicyName: body.sourcePolicyName,
    targetPolicyName: body.targetPolicyName,
    items,
    summary: { compatible: items.length, incompatible: 0 },
    sourceWarnings: [],
  });
}

async function mountWizard() {
  const router = await startRouter("/tools/storage-migrator/new");
  const wrapper = mount(JobNewWizardView, { global: { plugins: [router] } });
  await flushPromises();
  return { wrapper, router };
}

async function selectPolicyAndAttachments(wrapper: VueWrapper, names: string[]) {
  await wrapper.find("[data-testid='source-policy-select']").setValue("local-policy");
  await flushPromises();
  for (const name of names) {
    await wrapper.find(`[data-testid='attachment-checkbox-${name}']`).setValue(true);
  }
  await wrapper.find("[data-testid='wizard-next']").trigger("click");
  await flushPromises();
}

async function goToPrecheck(
  wrapper: VueWrapper,
  options: { attachments?: string[]; target?: string } = {}
) {
  await selectPolicyAndAttachments(wrapper, options.attachments ?? ["att-1"]);
  await wrapper
    .find(`[data-testid='target-policy-radio-${options.target ?? "cdn-policy"}']`)
    .setValue(true);
  await flushPromises();
  await wrapper.find("[data-testid='wizard-next']").trigger("click");
  await flushPromises();
}

async function goToPreview(
  wrapper: VueWrapper,
  options: { attachments?: string[]; target?: string } = {}
) {
  await goToPrecheck(wrapper, options);
  await wrapper.find("[data-testid='wizard-next']").trigger("click");
  await flushPromises();
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

describe("JobNewWizardView", () => {
  let selections: Map<string, string[]>;
  let analyses: Map<string, { task: Record<string, unknown>; result: any }>;
  let sequence: number;

  beforeEach(() => {
    Object.values(api).forEach((mock) => mock.mockReset());
    resetToastMock();
    selections = new Map();
    analyses = new Map();
    sequence = 0;

    api.listPolicies.mockResolvedValue({ items: POLICIES });
    api.listAttachmentGroups.mockResolvedValue({
      items: [
        { name: "group-a", displayName: "默认分组" },
        { name: "group-b", displayName: "封面" },
      ],
    });
    api.listAttachments.mockResolvedValue(attachmentsResult([attachment("att-1"), attachment("att-2")]));
    api.attachmentReferenceStats.mockResolvedValue({});
    api.precheck.mockImplementation(async (body: PrecheckRequest) => defaultPrecheck(body));
    api.preview.mockResolvedValue(previewResponse());
    api.cancelAnalysis.mockResolvedValue({});
    api.createSelection.mockImplementation(async () => {
      const id = `selection-${++sequence}`;
      selections.set(id, []);
      return {
        id,
        sourcePolicyName: "local-policy",
        targetPolicyName: "cdn-policy",
        total: 0,
        partCount: 0,
        finalized: false,
      };
    });
    api.appendSelectionNames.mockImplementation(async (id: string, names: string[]) => {
      const next = [...(selections.get(id) ?? []), ...names];
      selections.set(id, next);
      return {
        id,
        sourcePolicyName: "local-policy",
        targetPolicyName: "cdn-policy",
        total: next.length,
        partCount: 1,
        finalized: false,
      };
    });
    api.finalizeSelection.mockImplementation(async (id: string) => ({
      id,
      sourcePolicyName: "local-policy",
      targetPolicyName: "cdn-policy",
      total: selections.get(id)?.length ?? 0,
      partCount: 1,
      finalized: true,
    }));
    api.createAnalysis.mockImplementation(
      async (body: { type: "PRECHECK" | "PREVIEW"; selectionId: string }) => {
        const names = selections.get(body.selectionId) ?? [];
        const id = `${body.type.toLowerCase()}-${++sequence}`;
        const result =
          body.type === "PRECHECK"
            ? await api.precheck({
                sourcePolicyName: "local-policy",
                targetPolicyName: "cdn-policy",
                attachmentNames: names,
              })
            : await api.preview({
                sourcePolicyName: "local-policy",
                targetPolicyName: "cdn-policy",
                attachmentNames: names,
                options: { rewriteReferences: true },
              });
        const precheck = body.type === "PRECHECK";
        const records = precheck ? [] : result.records ?? [];
        const impacts = precheck ? [] : result.attachments ?? [];
        const errors = precheck ? [] : result.scanErrors ?? [];
        const task = {
          id,
          type: body.type,
          status: "COMPLETED",
          sourcePolicyName: "local-policy",
          targetPolicyName: "cdn-policy",
          selectionId: body.selectionId,
          total: names.length,
          processed: names.length,
          attempts: 0,
          updatedAt: "2026-12-25T10:30:00Z",
          precheck: { pageCount: precheck ? 1 : 0, total: precheck ? names.length : 0 },
          records: { pageCount: records.length > 0 ? 1 : 0, total: records.length },
          impacts: { pageCount: impacts.length > 0 ? 1 : 0, total: names.length },
          errors: { pageCount: errors.length > 0 ? 1 : 0, total: errors.length },
        };
        analyses.set(id, { task, result });
        return task;
      }
    );
    api.getAnalysis.mockImplementation(async (id: string) => analyses.get(id)?.task);
    api.getPrecheckPage.mockImplementation(async (id: string) => {
      const entry = analyses.get(id)!;
      const result = entry.result;
      return {
        page: 1,
        size: 20,
        pageCount: 1,
        total: entry.task.total,
        complete: true,
        targetPolicy: result.targetPolicy,
        items: result.items ?? [],
        warnings: result.sourceWarnings ?? [],
        summaryCompatible: String(result.summary?.compatible ?? 0),
        summaryIncompatible: String(result.summary?.incompatible ?? 0),
      };
    });
    api.getPreviewSummary.mockImplementation(async (id: string) => {
      const result = analyses.get(id)!.result;
      return {
        summary: result.summary,
        sameLineage: result.sameLineageLiveAttachments ?? [],
        errorCount: (result.scanErrors ?? []).length,
      };
    });
    api.getPreviewRecordPage.mockImplementation(async (id: string) => {
      const result = analyses.get(id)!.result;
      return {
        page: 1,
        size: 50,
        pageCount: 1,
        total: result.records?.length ?? 0,
        complete: true,
        records: result.records ?? [],
      };
    });
    api.getImpactPage.mockImplementation(async (id: string) => {
      const result = analyses.get(id)!.result;
      return {
        page: 1,
        size: 50,
        pageCount: 1,
        total: result.attachments?.length ?? 0,
        items: result.attachments ?? [],
      };
    });
    api.getPreviewErrorPage.mockImplementation(async (id: string) => {
      const result = analyses.get(id)!.result;
      return {
        page: 1,
        size: 50,
        pageCount: (result.scanErrors?.length ?? 0) > 0 ? 1 : 0,
        total: result.scanErrors?.length ?? 0,
        items: result.scanErrors ?? [],
      };
    });
  });

  it("shows reference stats as unavailable instead of zero when the stats request fails", async () => {
    api.listAttachments.mockResolvedValue(
      attachmentsResult([attachment("att-1", { referenceStats: undefined })])
    );
    api.attachmentReferenceStats.mockRejectedValue(new Error("boom"));
    const { wrapper } = await mountWizard();

    await wrapper.find("[data-testid='source-policy-select']").setValue("local-policy");
    await flushPromises();
    await wrapper.find("[data-testid='attachment-checkbox-att-1']").setValue(true);
    await wrapper.find("[data-testid='reference-stats']").trigger("click");
    await flushPromises();

    expect(wrapper.text()).toContain("引用统计不可用");
    expect(wrapper.text()).not.toContain("引用 0 条记录");
  });

  it("shows reference stats as unavailable when the stats response omits an attachment", async () => {
    api.listAttachments.mockResolvedValue(
      attachmentsResult([
        attachment("att-1", { referenceStats: undefined }),
        attachment("att-2", { referenceStats: undefined }),
      ])
    );
    api.attachmentReferenceStats.mockResolvedValue({
      "att-1": {
        referencedRecordCount: 1,
        byModel: [
          { group: "content.halo.run", version: "v1alpha1", kind: "Post", recordCount: 1 },
        ],
      },
    });
    const { wrapper } = await mountWizard();

    await wrapper.find("[data-testid='source-policy-select']").setValue("local-policy");
    await flushPromises();
    await wrapper.find("[data-testid='attachment-checkbox-att-1']").setValue(true);
    await wrapper.find("[data-testid='attachment-checkbox-att-2']").setValue(true);
    await wrapper.find("[data-testid='reference-stats']").trigger("click");
    await flushPromises();

    expect(wrapper.text()).toContain("引用 1 条记录");
    expect(wrapper.text()).toContain("引用统计不可用");
    expect(wrapper.text()).not.toContain("引用 0 条记录");
  });

  it("requests reference stats for all selected attachments in one request without bypassing cache", async () => {
    const items = Array.from({ length: 205 }, (_, index) =>
      attachment(`att-${index + 1}`, { referenceStats: undefined })
    );
    api.listAttachments.mockImplementation(
      async (params: { page: number; size: number }) => {
        if (params.size === 200) {
          const start = (params.page - 1) * 200;
          return {
            page: params.page,
            size: 200,
            total: items.length,
            items: items.slice(start, start + 200),
            first: params.page === 1,
            last: params.page === 2,
            hasNext: params.page === 1,
            hasPrevious: params.page === 2,
            totalPages: 2,
          };
        }
        return attachmentsResult(items.slice(0, 10), items.length);
      }
    );
    api.attachmentReferenceStats.mockResolvedValue(
      Object.fromEntries(
        items.map((item) => [
          item.name,
          { referencedRecordCount: 1, byModel: [] },
        ])
      )
    );
    const { wrapper } = await mountWizard();

    await wrapper.find("[data-testid='source-policy-select']").setValue("local-policy");
    await flushPromises();
    await wrapper.find("[data-testid='select-all-policy']").trigger("click");
    await flushPromises();
    await wrapper.find("[data-testid='reference-stats']").trigger("click");
    await flushPromises();

    expect(api.attachmentReferenceStats).toHaveBeenCalledTimes(1);
    const body = api.attachmentReferenceStats.mock.calls[0]![0] as {
      attachmentNames: string[];
      refresh?: boolean;
    };
    expect(body.attachmentNames).toHaveLength(205);
    expect(body).not.toHaveProperty("refresh");
    expect(wrapper.text()).toContain("205");
  });

  it("loads policies, lists attachments and supports selection, filtering and pagination", async () => {
    api.listAttachments.mockResolvedValue(
      attachmentsResult([attachment("att-1"), attachment("att-2")], 25)
    );
    const { wrapper } = await mountWizard();

    const select = wrapper.find("[data-testid='source-policy-select']");
    expect(select.findAll("option")).toHaveLength(3);
    expect(wrapper.text()).toContain("本地存储");

    await select.setValue("local-policy");
    await flushPromises();
    expect(api.listAttachments).toHaveBeenCalledWith({
      policy: "local-policy",
      keyword: undefined,
      mediaType: undefined,
      groupName: undefined,
      page: 1,
      size: 10,
    });
    expect(wrapper.findAll("[data-testid='attachment-row']")).toHaveLength(2);
    expect(wrapper.text()).toContain("att-1.png");
    expect(wrapper.text()).toContain("引用 2 条记录（Post 2）");
    expect(wrapper.text()).toContain("100 KB");

    const next = wrapper.find("[data-testid='wizard-next']");
    expect(next.attributes("disabled")).toBeDefined();

    expect(wrapper.find("[data-testid='selected-total-size']").exists()).toBe(false);

    await wrapper.find("[data-testid='attachment-checkbox-att-1']").setValue(true);
    expect(wrapper.find("[data-testid='selected-count']").text()).toContain("1");
    expect(wrapper.find("[data-testid='selected-total-size']").text()).toContain("100 KB");
    expect(next.attributes("disabled")).toBeUndefined();

    await wrapper.find("[data-testid='select-all-page']").setValue(true);
    await flushPromises();
    expect(wrapper.find("[data-testid='selected-count']").text()).toContain("2");
    expect(wrapper.find("[data-testid='selected-total-size']").text()).toContain("200 KB");

    await wrapper.find("[data-testid='select-all-page']").setValue(false);
    await flushPromises();
    expect(wrapper.find("[data-testid='selected-count']").text()).toContain("0");
    expect(next.attributes("disabled")).toBeDefined();

    await wrapper.find("[data-testid='attachment-keyword']").setValue("cover");
    await wrapper.find("form").trigger("submit");
    await flushPromises();
    expect(api.listAttachments).toHaveBeenLastCalledWith({
      policy: "local-policy",
      keyword: "cover",
      mediaType: undefined,
      groupName: undefined,
      page: 1,
      size: 10,
    });

    await wrapper.find("[data-testid='attachment-media-type']").setValue("image");
    await flushPromises();
    expect(api.listAttachments).toHaveBeenLastCalledWith({
      policy: "local-policy",
      keyword: "cover",
      mediaType: "image",
      groupName: undefined,
      page: 1,
      size: 10,
    });

    const mediaTypeOptions = wrapper
      .find("[data-testid='attachment-media-type']")
      .findAll("option")
      .map((option) => option.text().trim());
    expect(mediaTypeOptions).toEqual(["全部类型", "图片", "视频", "音频", "文件"]);

    await wrapper.find("[data-testid='attachment-group']").setValue("group-b");
    await flushPromises();
    expect(api.listAttachments).toHaveBeenLastCalledWith({
      policy: "local-policy",
      keyword: "cover",
      mediaType: "image",
      groupName: "group-b",
      page: 1,
      size: 10,
    });

    const detailLink = wrapper.find("[data-testid='attachment-detail-link-att-1']");
    expect(wrapper.find("[data-testid='attachment-detail-modal']").exists()).toBe(false);
    await detailLink.trigger("click");
    await flushPromises();
    const detailModal = wrapper.find("[data-testid='attachment-detail-modal']");
    expect(detailModal.exists()).toBe(true);
    expect(detailModal.find("h3").text()).toBe("附件：att-1.png");
    expect(detailModal.text()).toContain("存储策略");
    expect(detailModal.text()).toContain("本地存储");
    expect(detailModal.text()).toContain("所在分组");
    expect(detailModal.text()).toContain("附件名称");
    expect(detailModal.text()).toContain("文件类型");
    expect(detailModal.text()).toContain("image/png");
    expect(detailModal.text()).toContain("100 KB");
    expect(detailModal.text()).toContain("/upload/att-1.png");
    await detailModal
      .findAll("button")
      .find((button) => button.text().includes("关闭"))!
      .trigger("click");
    await flushPromises();
    expect(wrapper.find("[data-testid='attachment-detail-modal']").exists()).toBe(false);

    const pagination = wrapper.findComponent({ name: "VPagination" });
    expect(pagination.props("sizeOptions")).toContain(200);
    pagination.vm.$emit("change", { page: 2, size: 200 });
    await flushPromises();
    expect(api.listAttachments).toHaveBeenLastCalledWith({
      policy: "local-policy",
      keyword: "cover",
      mediaType: "image",
      groupName: "group-b",
      page: 2,
      size: 200,
    });
  });

  it("selects all attachments of the source policy across pages", async () => {
    api.listAttachments.mockImplementation(async (params: { page: number }) => ({
      page: params.page,
      size: 200,
      total: 3,
      items: params.page === 1
        ? [attachment("att-1"), attachment("att-2")]
        : [attachment("att-3")],
      first: params.page === 1,
      last: params.page === 2,
      hasNext: params.page === 1,
      hasPrevious: params.page === 2,
      totalPages: 2,
    }));
    const { wrapper } = await mountWizard();

    await wrapper.find("[data-testid='source-policy-select']").setValue("local-policy");
    await flushPromises();

    const button = wrapper.find("[data-testid='select-all-policy']");
    expect(button.text()).toContain("选择该存储策略下的全部附件（3）");
    await button.trigger("click");
    await flushPromises();
    expect(api.listAttachments).toHaveBeenLastCalledWith({
      policy: "local-policy",
      keyword: undefined,
      mediaType: undefined,
      groupName: undefined,
      page: 2,
      size: 200,
    });
    expect(wrapper.find("[data-testid='selected-count']").text()).toContain("3");
    expect(wrapper.find("[data-testid='selected-total-size']").text()).toContain("300 KB");

    api.listAttachments.mockResolvedValue(attachmentsResult([attachment("att-1")], 2));
    await wrapper.find("[data-testid='attachment-keyword']").setValue("cover");
    await wrapper.find("form").trigger("submit");
    await flushPromises();
    expect(wrapper.find("[data-testid='select-all-policy']").text()).toContain(
      "选择筛选结果中的全部附件（2）"
    );
  });

  it("shows status tags without a status filter and no host network speed", async () => {
    api.listAttachments.mockResolvedValue(
      attachmentsResult([
        attachment("att-1", {
          migrationStatus: "MIGRATED",
          migrationState: { latestJobName: "job-1" },
        }),
        attachment("att-2", { migrationStatus: "FAILED" }),
      ])
    );
    const { wrapper } = await mountWizard();

    expect(wrapper.find("[data-testid='network-speed']").exists()).toBe(false);

    await wrapper.find("[data-testid='source-policy-select']").setValue("local-policy");
    await flushPromises();
    expect(wrapper.find("[data-testid='attachment-status']").exists()).toBe(false);
    expect(
      wrapper
        .findAll("[data-testid='attachment-status-tag']")
        .map((tag) => tag.text().trim())
    ).toEqual(["已转存", "转存失败"]);

    await wrapper.find("[data-testid='attachment-keyword']").setValue("broken");
    await wrapper.find("form").trigger("submit");
    await flushPromises();
    expect(api.listAttachments).toHaveBeenLastCalledWith({
      policy: "local-policy",
      keyword: "broken",
      mediaType: undefined,
      groupName: undefined,
      page: 1,
      size: 10,
    });

    const resetButton = wrapper
      .findAll("button")
      .find((button) => button.text().trim() === "重置")!;
    await resetButton.trigger("click");
    await flushPromises();
    expect(api.listAttachments).toHaveBeenLastCalledWith({
      policy: "local-policy",
      keyword: undefined,
      mediaType: undefined,
      groupName: undefined,
      page: 1,
      size: 10,
    });
  });

  it("shows pagination bars for precheck results, affected records and attachment impacts on a single page", async () => {
    const { wrapper } = await mountWizard();
    await goToPrecheck(wrapper, { attachments: ["att-1", "att-2"] });
    expect(wrapper.find("[data-testid='precheck-pagination']").exists()).toBe(true);

    await wrapper.find("[data-testid='wizard-next']").trigger("click");
    await flushPromises();
    expect(wrapper.find("[data-testid='preview-pagination']").exists()).toBe(true);
    expect(wrapper.find("[data-testid='preview-attachments-pagination']").exists()).toBe(true);
  });

  it("shows empty states and retries failed policy or attachment loads", async () => {
    api.listPolicies.mockRejectedValueOnce(
      new MigrationApiError("存储策略加载失败", { code: "migration.internal", status: 500 })
    );
    const { wrapper } = await mountWizard();
    expect(wrapper.text()).toContain("存储策略加载失败");

    api.listPolicies.mockResolvedValueOnce({ items: POLICIES });
    const retryPolicies = wrapper
      .findAll("button")
      .find((button) => button.text().trim() === "重试")!;
    await retryPolicies.trigger("click");
    await flushPromises();
    expect(wrapper.find("[data-testid='source-policy-select']").exists()).toBe(true);

    api.listAttachments.mockResolvedValueOnce(attachmentsResult([]));
    await wrapper.find("[data-testid='source-policy-select']").setValue("local-policy");
    await flushPromises();
    expect(wrapper.text()).toContain("没有符合条件的附件");
    expect(wrapper.text()).toContain("该存储策略下暂无可转存的附件");

    api.listAttachments.mockRejectedValueOnce(
      new MigrationApiError("附件列表加载失败", { code: "migration.internal", status: 500 })
    );
    await wrapper.find("[data-testid='attachment-keyword']").setValue("cover");
    await wrapper.find("form").trigger("submit");
    await flushPromises();
    expect(wrapper.text()).toContain("附件列表加载失败");

    api.listAttachments.mockResolvedValueOnce(
      attachmentsResult([attachment("att-9", { displayName: "found.png" })])
    );
    const retryAttachments = wrapper
      .findAll("button")
      .find((button) => button.text().trim() === "重试")!;
    await retryAttachments.trigger("click");
    await flushPromises();
    expect(wrapper.text()).toContain("found.png");
  });

  it("shows an empty state when no policies exist", async () => {
    api.listPolicies.mockResolvedValue({ items: [] });
    const { wrapper } = await mountWizard();
    expect(wrapper.text()).toContain("暂无可用存储策略");
  });

  it("step two excludes the source policy and only selects the target policy", async () => {
    const { wrapper } = await mountWizard();
    await selectPolicyAndAttachments(wrapper, ["att-1"]);

    const sourceRadio = wrapper.find("[data-testid='target-policy-radio-local-policy']");
    expect(sourceRadio.attributes("disabled")).toBeDefined();
    const targetRadio = wrapper.find("[data-testid='target-policy-radio-cdn-policy']");
    expect(targetRadio.attributes("disabled")).toBeUndefined();

    expect(wrapper.find("[data-testid='rewrite-references-switch']").exists()).toBe(false);
    expect(wrapper.find("[data-testid='rewrite-deferred-notice']").exists()).toBe(false);
    expect(wrapper.text()).not.toContain("链接引用改写");
    expect(wrapper.find("[data-testid='wizard-next']").attributes("disabled")).toBeDefined();

    await targetRadio.setValue(true);
    await flushPromises();
    expect(wrapper.find("[data-testid='wizard-next']").attributes("disabled")).toBeUndefined();
  });

  it("precheck disables incompatible rows, skips them on select-all and shows warnings", async () => {
    api.precheck.mockResolvedValueOnce(
      precheckResponse({
        items: [
          { attachmentName: "att-1", displayName: "att-1.png", result: "COMPATIBLE", reasons: [] },
          {
            attachmentName: "att-2",
            displayName: "att-2.png",
            result: "INCOMPATIBLE",
            reasons: [{ code: "FILE_TOO_LARGE", message: "文件大小 20 MB 超过目标策略上限 10 MB" }],
          },
        ],
        summary: { compatible: 1, incompatible: 1 },
        sourceWarnings: [
          {
            attachmentName: "att-1",
            code: "SOURCE_UNREACHABLE",
            message: "旧附件公开链接不可达，转存可能失败",
          },
        ],
      })
    );
    const { wrapper } = await mountWizard();
    await goToPrecheck(wrapper, { attachments: ["att-1", "att-2"] });

    expect(api.precheck).toHaveBeenCalledWith({
      sourcePolicyName: "local-policy",
      targetPolicyName: "cdn-policy",
      attachmentNames: ["att-1", "att-2"],
    });
    expect(wrapper.find("[data-testid='precheck-summary']").text()).toContain("可转存 1");
    expect(wrapper.find("[data-testid='precheck-summary']").text()).toContain("不可兼容 1");

    const checkbox1 = wrapper.find("[data-testid='precheck-checkbox-att-1']");
    const checkbox2 = wrapper.find("[data-testid='precheck-checkbox-att-2']");
    expect((checkbox1.element as HTMLInputElement).checked).toBe(true);
    expect(checkbox2.attributes("disabled")).toBeDefined();
    expect((checkbox2.element as HTMLInputElement).checked).toBe(false);

    expect(wrapper.text()).toContain("FILE_TOO_LARGE");
    expect(wrapper.text()).toContain("超过目标策略上限");
    const warnings = wrapper.find("[data-testid='source-warnings']");
    expect(warnings.text()).toContain("SOURCE_UNREACHABLE");
    expect(warnings.text()).toContain("旧附件公开链接不可达");
    expect(warnings.text()).toContain("att-1.png");

    expect(wrapper.find("[data-testid='accepted-count']").text()).toContain("1");
    await wrapper
      .findAll("button")
      .find((button) => button.text().includes("清空选择"))!
      .trigger("click");
    await flushPromises();
    expect(wrapper.find("[data-testid='accepted-count']").text()).toContain("0");
    expect(wrapper.find("[data-testid='wizard-next']").attributes("disabled")).toBeDefined();

    await wrapper.find("[data-testid='select-all-compatible']").trigger("click");
    await flushPromises();
    expect(wrapper.find("[data-testid='accepted-count']").text()).toContain("1");
    expect(wrapper.find("[data-testid='wizard-next']").attributes("disabled")).toBeUndefined();

    await wrapper.find("[data-testid='wizard-next']").trigger("click");
    await flushPromises();
    expect(api.preview).toHaveBeenCalledWith({
      sourcePolicyName: "local-policy",
      targetPolicyName: "cdn-policy",
      attachmentNames: ["att-1"],
      options: { rewriteReferences: true },
    });
  });

  it("blocks progress when all attachments are incompatible or precheck fails", async () => {
    api.precheck.mockResolvedValueOnce(
      precheckResponse({
        items: [
          {
            attachmentName: "att-1",
            displayName: "att-1.png",
            result: "INCOMPATIBLE",
            reasons: [{ code: "TYPE_NOT_ALLOWED", message: "文件类型不在允许范围内" }],
          },
        ],
        summary: { compatible: 0, incompatible: 1 },
        sourceWarnings: [],
      })
    );
    const { wrapper } = await mountWizard();
    await goToPrecheck(wrapper, { attachments: ["att-1"] });
    expect(wrapper.find("[data-testid='no-compatible-notice']").exists()).toBe(true);
    expect(wrapper.find("[data-testid='wizard-next']").attributes("disabled")).toBeDefined();
    expect(api.preview).not.toHaveBeenCalled();
  });

  it("retries a failed precheck and displays mapping conflicts", async () => {
    api.precheck.mockRejectedValueOnce(
      new MigrationApiError("所选附件存在链接映射冲突，请调整选择后重试", {
        code: "migration.mapping.conflict",
        status: 409,
        details: {
          conflicts: [
            { oldUrl: "https://old.example.com/a.png", attachmentNames: ["att-1", "att-2"] },
          ],
        },
      })
    );
    const { wrapper } = await mountWizard();
    await goToPrecheck(wrapper, { attachments: ["att-1"] });

    expect(wrapper.text()).toContain("兼容性预检失败");
    expect(wrapper.text()).toContain("https://old.example.com/a.png ← att-1、att-2");

    api.precheck.mockImplementationOnce(async (body: PrecheckRequest) => defaultPrecheck(body));
    const retryButton = wrapper
      .findAll("button")
      .find((button) => button.text().trim() === "重试")!;
    await retryButton.trigger("click");
    await flushPromises();
    expect(wrapper.find("[data-testid='precheck-list']").exists()).toBe(true);
    expect(wrapper.find("[data-testid='wizard-next']").attributes("disabled")).toBeUndefined();
  });

  it("re-renders when target policy or attachments change on the precheck step", async () => {
    const { wrapper } = await mountWizard();
    await goToPrecheck(wrapper, { attachments: ["att-1"] });
    expect(api.precheck).toHaveBeenCalledTimes(1);

    await wrapper.find("[data-testid='wizard-prev']").trigger("click");
    await flushPromises();
    await wrapper.find("[data-testid='wizard-prev']").trigger("click");
    await flushPromises();
    // Back on step 1, add another attachment: precheck result is invalidated.
    await wrapper.find("[data-testid='attachment-checkbox-att-2']").setValue(true);
    await flushPromises();
    expect(wrapper.find("[data-testid='wizard-next']").attributes("disabled")).toBeUndefined();

    await wrapper.find("[data-testid='wizard-next']").trigger("click");
    await flushPromises();
    await wrapper.find("[data-testid='wizard-next']").trigger("click");
    await flushPromises();
    expect(api.precheck).toHaveBeenCalledTimes(2);
    expect(api.precheck).toHaveBeenLastCalledWith({
      sourcePolicyName: "local-policy",
      targetPolicyName: "cdn-policy",
      attachmentNames: ["att-1", "att-2"],
    });
  });

  it("shows preview impact grouped by model with model and field filters", async () => {
    api.preview.mockResolvedValue(
      previewResponse({
        sameLineageLiveAttachments: [
          {
            attachmentName: "att-old",
            lineage: "att-1",
            policyName: "cdn-policy",
            permalink: "https://cdn.example.com/a.png",
            reason: "同血统仍存活但未被选中，其 URL 不参与本次映射与改写",
          },
        ],
        scanErrors: [
          {
            group: "custom.litx.cn",
            version: "v1alpha1",
            kind: "Widget",
            name: "widget-1",
            message: "读取失败",
          },
        ],
      })
    );
    const { wrapper } = await mountWizard();
    await goToPreview(wrapper, { attachments: ["att-1", "att-2"] });

    expect(wrapper.find("[data-testid='preview-summary']").text()).toContain("受影响记录 2");
    expect(wrapper.find("[data-testid='preview-summary']").text()).toContain("预计替换 3 次");
    expect(wrapper.find("[data-testid='preview-summary']").text()).toContain("涉及模型 2");
    expect(wrapper.findAll("[data-testid='preview-group']")).toHaveLength(2);
    expect(wrapper.text()).toContain("content.halo.run/v1alpha1/Post");
    expect(wrapper.text()).toContain("core/v1alpha1/ConfigMap");
    expect(wrapper.text()).toContain("示例文章");
    expect(wrapper.find("[data-testid='preview-fields']").text()).toContain("/spec/cover");
    expect(wrapper.text()).toContain("预计替换 1 次");

    const permalink = wrapper.find("a[href='/archives/example']");
    expect(permalink.exists()).toBe(true);

    expect(wrapper.find("[data-testid='same-lineage']").exists()).toBe(false);
    expect(wrapper.text()).not.toContain("同血统");
    expect(wrapper.find("[data-testid='scan-errors']").text()).toContain("Widget");
    expect(wrapper.find("[data-testid='scan-scope']").text()).toContain("排除 Attachment");

    const attachmentsTable = wrapper.text();
    expect(attachmentsTable).toContain("未被引用");
    expect(attachmentsTable).toContain("仍被引用");

    // Filter by model
    await wrapper.find("[data-testid='preview-model-filter']").setValue("/v1alpha1/ConfigMap");
    await flushPromises();
    expect(wrapper.findAll("[data-testid='preview-record']")).toHaveLength(1);
    expect(wrapper.find("[data-testid='preview-filter-count']").text()).toContain("1 / 2");

    // Reset model filter, filter by field path
    await wrapper.find("[data-testid='preview-model-filter']").setValue("");
    await wrapper.find("[data-testid='preview-field-filter']").setValue("/data/");
    await flushPromises();
    expect(wrapper.findAll("[data-testid='preview-record']")).toHaveLength(1);
    expect(wrapper.find("[data-testid='preview-fields']").text()).toContain("/data/default");

    await wrapper.find("[data-testid='preview-clear-filters']").trigger("click");
    await flushPromises();
    expect(wrapper.findAll("[data-testid='preview-record']")).toHaveLength(2);
  });

  it("disables submission while preview loads and after preview fails, then recovers", async () => {
    const pending = deferred<ReturnType<typeof previewResponse>>();
    api.preview.mockReturnValueOnce(pending.promise);
    const { wrapper } = await mountWizard();
    await goToPrecheck(wrapper, { attachments: ["att-1"] });
    await wrapper.find("[data-testid='wizard-next']").trigger("click");
    await flushPromises();

    expect(wrapper.text()).toContain("正在计算影响面…");
    expect(wrapper.find("[data-testid='submit-job']").attributes("disabled")).toBeDefined();
    expect(wrapper.find("[data-testid='submit-hint']").text()).toContain("正在计算影响面");

    pending.resolve(previewResponse());
    await flushPromises();
    expect(wrapper.find("[data-testid='submit-job']").attributes("disabled")).toBeUndefined();
  });

  it("shows preview errors with retry and keeps submission disabled", async () => {
    api.preview.mockRejectedValueOnce(
      new MigrationApiError("影响面预检失败", { code: "migration.internal", status: 500 })
    );
    const { wrapper } = await mountWizard();
    await goToPreview(wrapper, { attachments: ["att-1"] });

    expect(wrapper.text()).toContain("影响面预检失败");
    expect(wrapper.find("[data-testid='submit-job']").attributes("disabled")).toBeDefined();
    expect(wrapper.find("[data-testid='submit-hint']").text()).toContain("影响面预检失败");

    api.preview.mockResolvedValueOnce(previewResponse());
    const retryButton = wrapper
      .findAll("button")
      .find((button) => button.text().trim() === "重试")!;
    await retryButton.trigger("click");
    await flushPromises();
    expect(wrapper.find("[data-testid='submit-job']").attributes("disabled")).toBeUndefined();
  });

  it("submits a job and navigates to the detail placeholder", async () => {
    api.createJob.mockResolvedValue(jobDetail("job-new"));
    const { wrapper, router } = await mountWizard();
    await goToPreview(wrapper, { attachments: ["att-1", "att-2"] });

    await wrapper.find("[data-testid='submit-job']").trigger("click");
    await flushPromises();

    expect(api.createJob).toHaveBeenCalledWith({
      sourcePolicyName: "local-policy",
      targetPolicyName: "cdn-policy",
      attachmentNames: ["att-1", "att-2"],
    });
    const payload = api.createJob.mock.calls[0]![0] as Record<string, unknown>;
    expect(payload).not.toHaveProperty("oldAttachmentDisposition");
    expect(payload).not.toHaveProperty("newAttachmentDisposition");
    expect(toastMock.success).toHaveBeenCalled();
    expect(router.currentRoute.value.name).toBe("StorageMigratorJobDetail");
    expect(router.currentRoute.value.params.name).toBe("job-new");
  });

  it("jumps to the active job when creation returns alreadyActive", async () => {
    api.createJob.mockRejectedValue(
      new MigrationApiError("已有未收尾的迁移任务", {
        code: "migration.task.alreadyActive",
        status: 409,
        details: { activeJobName: "job-active", phase: "RUNNING", purpose: "MIGRATION" },
      })
    );
    const { wrapper, router } = await mountWizard();
    await goToPreview(wrapper, { attachments: ["att-1"] });

    await wrapper.find("[data-testid='submit-job']").trigger("click");
    await flushPromises();

    expect(toastMock.warning).toHaveBeenCalledWith("已有未收尾的迁移任务");
    expect(router.currentRoute.value.name).toBe("StorageMigratorJobDetail");
    expect(router.currentRoute.value.params.name).toBe("job-active");
  });

  it("shows mapping conflict, incompatible and ownership errors inline", async () => {
    const { wrapper } = await mountWizard();
    await goToPreview(wrapper, { attachments: ["att-1"] });

    api.createJob.mockRejectedValueOnce(
      new MigrationApiError("所选附件存在链接映射冲突", {
        code: "migration.mapping.conflict",
        status: 409,
        details: {
          conflicts: [
            { oldUrl: "https://old.example.com/a.png", attachmentNames: ["att-1", "att-2"] },
          ],
        },
      })
    );
    await wrapper.find("[data-testid='submit-job']").trigger("click");
    await flushPromises();
    expect(wrapper.find("[data-testid='submit-error']").text()).toContain("链接映射存在冲突");
    expect(wrapper.find("[data-testid='submit-error']").text()).toContain(
      "https://old.example.com/a.png ← att-1、att-2"
    );
    expect(toastMock.error).toHaveBeenCalled();

    api.createJob.mockRejectedValueOnce(
      new MigrationApiError("存在不兼容目标策略的附件", {
        code: "migration.precheck.incompatible",
        status: 422,
        details: {
          items: [{ attachmentName: "att-1", reasonCode: "FILE_TOO_LARGE", reason: "文件过大" }],
        },
      })
    );
    await wrapper.find("[data-testid='submit-job']").trigger("click");
    await flushPromises();
    expect(wrapper.find("[data-testid='submit-error']").text()).toContain(
      "存在不兼容目标策略的附件"
    );
    expect(wrapper.find("[data-testid='submit-error']").text()).toContain("att-1：文件过大");

    api.createJob.mockRejectedValueOnce(
      new MigrationApiError("所选附件不属于源存储策略", {
        code: "migration.request.attachmentNotInSourcePolicy",
        status: 422,
        details: { attachmentNames: ["att-1"], reason: "policy_mismatch" },
      })
    );
    await wrapper.find("[data-testid='submit-job']").trigger("click");
    await flushPromises();
    expect(wrapper.find("[data-testid='submit-error']").text()).toContain(
      "att-1：policy_mismatch"
    );
  });

  it("invalidates preview when accepted attachments change and recalculates", async () => {
    const { wrapper } = await mountWizard();
    await goToPreview(wrapper, { attachments: ["att-1", "att-2"] });
    expect(api.preview).toHaveBeenCalledTimes(1);
    expect(api.preview).toHaveBeenLastCalledWith({
      sourcePolicyName: "local-policy",
      targetPolicyName: "cdn-policy",
      attachmentNames: ["att-1", "att-2"],
      options: { rewriteReferences: true },
    });

    // Go back to precheck step and uncheck att-2.
    await wrapper.find("[data-testid='wizard-prev']").trigger("click");
    await flushPromises();
    await wrapper.find("[data-testid='precheck-checkbox-att-2']").setValue(false);
    await flushPromises();

    const secondPreview = deferred<ReturnType<typeof previewResponse>>();
    api.preview.mockReturnValueOnce(secondPreview.promise);
    await wrapper.find("[data-testid='wizard-next']").trigger("click");
    await flushPromises();

    expect(api.preview).toHaveBeenCalledTimes(2);
    expect(api.preview).toHaveBeenLastCalledWith({
      sourcePolicyName: "local-policy",
      targetPolicyName: "cdn-policy",
      attachmentNames: ["att-1"],
      options: { rewriteReferences: true },
    });
    expect(wrapper.find("[data-testid='submit-job']").attributes("disabled")).toBeDefined();

    secondPreview.resolve(previewResponse());
    await flushPromises();
    expect(wrapper.find("[data-testid='submit-job']").attributes("disabled")).toBeUndefined();
  });

  it("paginates precheck rows across pages while preserving selection", async () => {
    const names = Array.from({ length: 25 }, (_, index) => `att-${index + 1}`);
    api.listAttachments.mockResolvedValue(
      attachmentsResult(names.map((name) => attachment(name)), 25)
    );
    const { wrapper } = await mountWizard();
    await wrapper.find("[data-testid='source-policy-select']").setValue("local-policy");
    await flushPromises();
    await wrapper.find("[data-testid='select-all-page']").setValue(true);
    await flushPromises();
    await wrapper.find("[data-testid='wizard-next']").trigger("click");
    await flushPromises();
    await wrapper
      .find("[data-testid='target-policy-radio-cdn-policy']")
      .setValue(true);
    await flushPromises();
    await wrapper.find("[data-testid='wizard-next']").trigger("click");
    await flushPromises();

    expect(wrapper.findAll("[data-testid='precheck-row']")).toHaveLength(10);
    expect(wrapper.find("[data-testid='accepted-count']").text()).toContain("25");
    const pagination = wrapper
      .find("[data-testid='precheck-pagination']")
      .findComponent({ name: "VPagination" });
    expect(pagination.exists()).toBe(true);
    pagination.vm.$emit("change", { page: 2, size: 10 });
    await flushPromises();
    expect(wrapper.findAll("[data-testid='precheck-row']")).toHaveLength(10);
    pagination.vm.$emit("change", { page: 3, size: 10 });
    await flushPromises();
    expect(wrapper.findAll("[data-testid='precheck-row']")).toHaveLength(5);
    expect(wrapper.find("[data-testid='accepted-count']").text()).toContain("25");
  });

  it("paginates preview records and attachment impact rows", async () => {
    const records = Array.from({ length: 25 }, (_, index) => ({
      group: "content.halo.run",
      version: "v1alpha1",
      kind: "Post",
      name: `post-${index + 1}`,
      displayLabel: `文章 ${index + 1}`,
      permalink: `/archives/${index + 1}`,
      fields: [
        {
          path: "/spec/cover",
          attachmentNames: ["att-1"],
          estimatedReplacements: 1,
        },
      ],
    }));
    const impacts = Array.from({ length: 25 }, (_, index) => ({
      attachmentName: `att-${index + 1}`,
      displayName: `att-${index + 1}.png`,
      referencedRecordCount: 1,
      byModel: [
        { group: "content.halo.run", version: "v1alpha1", kind: "Post", recordCount: 1 },
      ],
      noReference: false,
    }));
    api.preview.mockResolvedValue(
      previewResponse({ records, attachments: impacts })
    );
    const { wrapper } = await mountWizard();
    await goToPreview(wrapper, { attachments: ["att-1"] });

    expect(wrapper.findAll("[data-testid='preview-record']")).toHaveLength(10);
    const recordsPagination = wrapper
      .find("[data-testid='preview-pagination']")
      .findComponent({ name: "VPagination" });
    recordsPagination.vm.$emit("change", { page: 2, size: 10 });
    await flushPromises();
    expect(wrapper.findAll("[data-testid='preview-record']")).toHaveLength(10);
    recordsPagination.vm.$emit("change", { page: 3, size: 10 });
    await flushPromises();
    expect(wrapper.findAll("[data-testid='preview-record']")).toHaveLength(5);

    expect(wrapper.findAll("[data-testid='preview-attachment']")).toHaveLength(10);
    const impactsPagination = wrapper
      .find("[data-testid='preview-attachments-pagination']")
      .findComponent({ name: "VPagination" });
    impactsPagination.vm.$emit("change", { page: 2, size: 10 });
    await flushPromises();
    expect(wrapper.findAll("[data-testid='preview-attachment']")).toHaveLength(10);
    impactsPagination.vm.$emit("change", { page: 3, size: 10 });
    await flushPromises();
    expect(wrapper.findAll("[data-testid='preview-attachment']")).toHaveLength(5);
  });
});
