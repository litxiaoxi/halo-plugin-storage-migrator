import { mount } from "@vue/test-utils";
import { describe, expect, it, vi } from "vitest";
import { jobDetail } from "@/test/factories";
import RewriteDecisionPanel from "../RewriteDecisionPanel.vue";

vi.mock("@halo-dev/components", () => import("@/test/halo-components"));

describe("RewriteDecisionPanel", () => {
  it("keeps the selected choice when the job object refreshes with the same name and phase", async () => {
    const job = jobDetail("job-1", {
      phase: "AWAITING_REWRITE_DECISION",
      rewriteReferences: null,
      transferredCount: 1,
    });
    const wrapper = mount(RewriteDecisionPanel, { props: { job } });

    await wrapper.find("[data-testid='rewrite-decision-SKIP']").setValue(true);
    expect(wrapper.emitted("decide")).toBeUndefined();

    await wrapper.setProps({
      job: jobDetail("job-1", {
        phase: "AWAITING_REWRITE_DECISION",
        rewriteReferences: null,
        transferredCount: 1,
      }),
    });
    expect(
      (wrapper.find("[data-testid='rewrite-decision-SKIP']").element as HTMLInputElement)
        .checked
    ).toBe(true);
    await wrapper.find("[data-testid='rewrite-decision-submit']").trigger("click");
    expect(wrapper.find("[data-testid='rewrite-skip-confirm-modal']").exists()).toBe(true);
    expect(wrapper.emitted("decide")).toBeUndefined();
    await wrapper.find("[data-testid='rewrite-skip-confirm-submit']").trigger("click");
    expect(wrapper.emitted("decide")).toEqual([[false]]);
  });

  it("emits the rewrite decision without a second confirmation", async () => {
    const wrapper = mount(RewriteDecisionPanel, {
      props: {
        job: jobDetail("job-1", {
          phase: "AWAITING_REWRITE_DECISION",
          rewriteReferences: null,
        }),
      },
    });

    await wrapper.find("[data-testid='rewrite-decision-REWRITE']").setValue(true);
    await wrapper.find("[data-testid='rewrite-decision-submit']").trigger("click");
    expect(wrapper.emitted("decide")).toEqual([[true]]);
    expect(wrapper.find("[data-testid='rewrite-skip-confirm-modal']").exists()).toBe(false);
  });

  it("does not emit the decision when the skip confirmation is cancelled", async () => {
    const wrapper = mount(RewriteDecisionPanel, {
      props: {
        job: jobDetail("job-1", {
          phase: "AWAITING_REWRITE_DECISION",
          rewriteReferences: null,
        }),
      },
    });

    await wrapper.find("[data-testid='rewrite-decision-SKIP']").setValue(true);
    await wrapper.find("[data-testid='rewrite-decision-submit']").trigger("click");
    expect(wrapper.find("[data-testid='rewrite-skip-confirm-modal']").exists()).toBe(true);
    await wrapper.find("[data-testid='rewrite-skip-confirm-cancel']").trigger("click");
    expect(wrapper.find("[data-testid='rewrite-skip-confirm-modal']").exists()).toBe(false);
    expect(wrapper.emitted("decide")).toBeUndefined();
  });

  it("clears the choice when the job phase changes", async () => {
    const wrapper = mount(RewriteDecisionPanel, {
      props: {
        job: jobDetail("job-1", {
          phase: "AWAITING_REWRITE_DECISION",
          rewriteReferences: null,
        }),
      },
    });

    await wrapper.find("[data-testid='rewrite-decision-REWRITE']").setValue(true);
    await wrapper.setProps({
      job: jobDetail("job-1", { phase: "AWAITING_CONFIRM", rewriteReferences: null }),
    });
    expect(
      (wrapper.find("[data-testid='rewrite-decision-REWRITE']").element as HTMLInputElement)
        .checked
    ).toBe(false);
  });
});
