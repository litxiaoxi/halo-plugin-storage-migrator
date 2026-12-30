import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { AttachmentSummary, ListResult } from "@/api/types";
import { attachment, policy } from "@/test/factories";
import { startRouter } from "@/test/router";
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
  retryAnalysis: vi.fn(),
  getPrecheckPage: vi.fn(),
  getPreviewRecordPage: vi.fn(),
  getImpactPage: vi.fn(),
  getPreviewErrorPage: vi.fn(),
  getPreviewSummary: vi.fn(),
  createJob: vi.fn(),
}));

vi.mock("@/api/client", () => ({ storageMigratorApi: api }));
vi.mock("@halo-dev/components", () => import("@/test/halo-components"));

const source = policy();
const target = policy({
  name: "cdn-policy",
  displayName: "对象存储",
  templateName: "s3",
  configMapName: "cdn-policy-config",
  validatorSource: "INFERRED",
});

function list(items: AttachmentSummary[]): ListResult<AttachmentSummary> {
  return {
    page: 1,
    size: 10,
    total: items.length,
    items,
    first: true,
    last: true,
    hasNext: false,
    hasPrevious: false,
    totalPages: 1,
  };
}

function completed(type: "PRECHECK" | "PREVIEW") {
  return {
    id: `${type.toLowerCase()}-1`,
    type,
    status: "COMPLETED",
    sourcePolicyName: source.name,
    targetPolicyName: target.name,
    selectionId: "selection-1",
    total: 1,
    processed: 1,
    attempts: 0,
    updatedAt: "2026-12-30T00:00:00Z",
    precheck: { pageCount: 1, total: 1 },
    records: { pageCount: 1, total: 1 },
    impacts: { pageCount: 1, total: 1 },
    errors: { pageCount: 0, total: 0 },
  };
}

async function selectToPrecheck(wrapper: VueWrapper) {
  await wrapper.find("[data-testid='source-policy-select']").setValue(source.name);
  await flushPromises();
  await wrapper.find("[data-testid='attachment-checkbox-att-1']").setValue(true);
  await wrapper.find("[data-testid='wizard-next']").trigger("click");
  await flushPromises();
  await wrapper.find(`[data-testid='target-policy-radio-${target.name}']`).setValue(true);
  await wrapper.find("[data-testid='wizard-next']").trigger("click");
  await flushPromises();
}

describe("JobNewWizardView batched analysis", () => {
  beforeEach(() => {
    Object.values(api).forEach((mock) => mock.mockReset());
    api.listPolicies.mockResolvedValue({ items: [source, target] });
    api.listAttachmentGroups.mockResolvedValue({ items: [] });
    api.listAttachments.mockResolvedValue(list([attachment("att-1")]));
    api.attachmentReferenceStats.mockResolvedValue({});
    api.createSelection.mockResolvedValue({
      id: "selection-1", sourcePolicyName: source.name,
      targetPolicyName: target.name, total: 0, partCount: 0, finalized: false,
    });
    api.appendSelectionNames.mockResolvedValue({
      id: "selection-1", total: 1, partCount: 1,
      sourcePolicyName: source.name, targetPolicyName: target.name, finalized: false,
    });
    api.finalizeSelection.mockResolvedValue({
      id: "selection-1", total: 1, partCount: 1,
      sourcePolicyName: source.name, targetPolicyName: target.name, finalized: true,
    });
    api.cancelAnalysis.mockResolvedValue({});
  });

  it("runs precheck and impact preview as polling tasks", async () => {
    api.createAnalysis
      .mockResolvedValueOnce({ ...completed("PRECHECK"), status: "PENDING" })
      .mockResolvedValueOnce({ ...completed("PREVIEW"), status: "PENDING" });
    api.getAnalysis
      .mockResolvedValueOnce({ ...completed("PRECHECK"), status: "RUNNING" })
      .mockResolvedValueOnce(completed("PRECHECK"))
      .mockResolvedValueOnce({
        ...completed("PREVIEW"),
        errors: { pageCount: 1, total: 1 },
      });
    api.getPrecheckPage.mockResolvedValue({
      page: 1, size: 20, pageCount: 1, total: 1, complete: true,
      targetPolicy: target,
      items: [{
        attachmentName: "att-1", displayName: "att-1.png",
        result: "COMPATIBLE", reasons: [],
      }],
      warnings: [],
      summaryCompatible: "1", summaryIncompatible: "0",
    });
    api.getPreviewSummary.mockResolvedValue({
      summary: {
        affectedRecordCount: 1,
        affectedModels: [{ group: "content.halo.run", version: "v1alpha1", kind: "Post", recordCount: 1 }],
        estimatedReplacements: 1,
      },
      sameLineage: [],
      errorCount: 0,
    });
    api.getPreviewRecordPage.mockResolvedValue({
      page: 1, size: 50, pageCount: 1, total: 1, complete: true,
      records: [{
        group: "content.halo.run", version: "v1alpha1", kind: "Post", name: "post-1",
        displayLabel: "Post", fields: [{ path: "spec.content", attachmentNames: ["att-1"], estimatedReplacements: 1 }],
      }],
    });
    api.getImpactPage.mockResolvedValue({
      page: 1, size: 50, pageCount: 1, total: 1,
      items: [{ attachmentName: "att-1", displayName: "att-1.png", referencedRecordCount: 1, byModel: [], noReference: false }],
    });
    api.getPreviewErrorPage.mockResolvedValue({
      page: 1, size: 50, pageCount: 1, total: 1,
      items: [{
        group: "content.halo.run", version: "v1alpha1", kind: "Post", name: "post-9",
        message: "read failed",
      }],
    });

    const router = await startRouter("/tools/storage-migrator/new");
    const wrapper = mount(JobNewWizardView, { global: { plugins: [router] } });
    await flushPromises();
    await selectToPrecheck(wrapper);
    await new Promise((resolve) => setTimeout(resolve, 500));
    await flushPromises();

    expect(api.precheck).not.toHaveBeenCalled();
    expect(api.createAnalysis).toHaveBeenCalledWith({
      type: "PRECHECK",
      selectionId: "selection-1",
    });
    expect(wrapper.find("[data-testid='accepted-count']").text()).toContain("1");

    await wrapper.find("[data-testid='wizard-next']").trigger("click");
    await flushPromises();
    expect(api.preview).not.toHaveBeenCalled();
    expect(api.createAnalysis).toHaveBeenLastCalledWith({
      type: "PREVIEW",
      selectionId: "selection-1",
    });
    expect(api.getPreviewErrorPage).toHaveBeenCalledWith("preview-1", 1);
    expect(wrapper.findAll("[data-testid='preview-record']").length).toBe(1);
    expect(wrapper.find("[data-testid='scan-errors']").exists()).toBe(true);
  });
});
