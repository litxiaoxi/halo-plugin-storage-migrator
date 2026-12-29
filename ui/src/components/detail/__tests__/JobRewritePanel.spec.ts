import { mount } from "@vue/test-utils";
import { describe, expect, it, vi } from "vitest";
import { jobDetail, rewriteItemDetail } from "@/test/factories";
import JobRewritePanel from "../JobRewritePanel.vue";

vi.mock("@halo-dev/components", () => import("@/test/halo-components"));

describe("JobRewritePanel", () => {
  it("keeps conflict action choices when paging away and back", async () => {
    const job = jobDetail("job-1", {
      phase: "ROLLBACK_AWAITING_CONFLICT",
      rollbackConflictCount: 2,
      rewriteItemCount: 2,
    });
    const first = rewriteItemDetail("r1", { state: "ROLLBACK_CONFLICT" });
    const second = rewriteItemDetail("r2", { state: "ROLLBACK_CONFLICT" });
    const wrapper = mount(JobRewritePanel, {
      props: {
        job,
        rewriteItems: [first],
        total: 2,
        page: 1,
        size: 1,
        stateFilter: "ROLLBACK_CONFLICT",
        actionLoading: null,
      },
    });

    await wrapper.find("[data-testid='conflict-radio-OVERWRITE-r1']").setValue(true);

    await wrapper.setProps({ rewriteItems: [second], page: 2 });
    await wrapper.setProps({ rewriteItems: [first], page: 1 });

    expect(
      (
        wrapper.find("[data-testid='conflict-radio-OVERWRITE-r1']")
          .element as HTMLInputElement
      ).checked
    ).toBe(true);
  });

  it("asks for confirmation before rolling back a single record", async () => {
    const item = rewriteItemDetail("r1", { state: "REWRITTEN" });
    const wrapper = mount(JobRewritePanel, {
      props: {
        job: jobDetail("job-1", { phase: "AWAITING_CONFIRM" }),
        rewriteItems: [item],
        total: 1,
        page: 1,
        size: 10,
        stateFilter: "",
        actionLoading: null,
      },
    });

    await wrapper.find("[data-testid='rewrite-rollback-r1']").trigger("click");
    expect(wrapper.find("[data-testid='rewrite-rollback-confirm-modal']").exists()).toBe(true);
    expect(wrapper.emitted("rollback-item")).toBeUndefined();

    await wrapper.find("[data-testid='rewrite-rollback-confirm-submit']").trigger("click");
    expect(wrapper.find("[data-testid='rewrite-rollback-confirm-modal']").exists()).toBe(false);
    expect(wrapper.emitted("rollback-item")).toEqual([[item]]);
  });

  it("does not roll back when the single record confirmation is cancelled", async () => {
    const item = rewriteItemDetail("r1", { state: "REWRITTEN" });
    const wrapper = mount(JobRewritePanel, {
      props: {
        job: jobDetail("job-1", { phase: "AWAITING_CONFIRM" }),
        rewriteItems: [item],
        total: 1,
        page: 1,
        size: 10,
        stateFilter: "",
        actionLoading: null,
      },
    });

    await wrapper.find("[data-testid='rewrite-rollback-r1']").trigger("click");
    expect(wrapper.find("[data-testid='rewrite-rollback-confirm-modal']").exists()).toBe(true);
    await wrapper.find("[data-testid='rewrite-rollback-confirm-cancel']").trigger("click");
    expect(wrapper.find("[data-testid='rewrite-rollback-confirm-modal']").exists()).toBe(false);
    expect(wrapper.emitted("rollback-item")).toBeUndefined();
  });
});
