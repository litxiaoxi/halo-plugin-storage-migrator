import { mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import ReasonConfirmModal from "../ReasonConfirmModal.vue";

vi.mock("@halo-dev/components", () => import("@/test/halo-components"));

describe("ReasonConfirmModal", () => {
  beforeEach(() => {
    document.body.innerHTML = "";
  });

  it("requires checkbox and non-empty reason before confirming", async () => {
    const wrapper = mount(ReasonConfirmModal, {
      props: {
        visible: true,
        title: "强制终止迁移任务",
        description: "即将强制终止任务 job-1",
        confirmLabel: "强制终止任务",
        riskText: "此操作不可撤销",
      },
    });

    expect(wrapper.text()).toContain("强制终止迁移任务");
    expect(wrapper.text()).toContain("即将强制终止任务 job-1");
    expect(wrapper.text()).toContain("此操作不可撤销");

    const confirmButton = wrapper
      .findAll("button")
      .find((button) => button.text().includes("强制终止任务"))!;
    expect(confirmButton.attributes("disabled")).toBeDefined();

    await wrapper.find("input[type='checkbox']").setValue(true);
    expect(confirmButton.attributes("disabled")).toBeDefined();

    await wrapper.find("textarea").setValue("  任务卡死  ");
    expect(confirmButton.attributes("disabled")).toBeUndefined();

    await confirmButton.trigger("click");
    expect(wrapper.emitted("confirm")).toEqual([[{ reason: "任务卡死" }]]);
  });

  it("emits close and resets state when reopened", async () => {
    const wrapper = mount(ReasonConfirmModal, {
      props: {
        visible: true,
        title: "重新扫描并清理",
        confirmLabel: "确认清理",
      },
    });

    await wrapper.find("input[type='checkbox']").setValue(true);
    await wrapper.find("textarea").setValue("处理残留");
    await wrapper.find("textarea").setValue("");

    const cancelButton = wrapper
      .findAll("button")
      .find((button) => button.text().includes("取消"))!;
    await cancelButton.trigger("click");
    expect(wrapper.emitted("update:visible")).toEqual([[false]]);
    expect(wrapper.emitted("close")).toHaveLength(1);

    await wrapper.setProps({ visible: false });
    await wrapper.setProps({ visible: true });
    const checkbox = wrapper.find("input[type='checkbox']").element as HTMLInputElement;
    expect(checkbox.checked).toBe(false);
    expect((wrapper.find("textarea").element as HTMLTextAreaElement).value).toBe("");
  });

  it("supports optional reason and shows inline errors", async () => {
    const wrapper = mount(ReasonConfirmModal, {
      props: {
        visible: true,
        title: "无原因操作",
        confirmLabel: "执行",
        requireReason: false,
        loading: false,
        error: "操作失败",
      },
    });

    expect(wrapper.text()).toContain("操作失败");
    expect(wrapper.find("textarea").exists()).toBe(false);

    await wrapper.find("input[type='checkbox']").setValue(true);
    const confirmButton = wrapper
      .findAll("button")
      .find((button) => button.text().includes("执行"))!;
    await confirmButton.trigger("click");
    expect(wrapper.emitted("confirm")).toEqual([[{ reason: "" }]]);
  });

  it("blocks confirmation while loading", async () => {
    const wrapper = mount(ReasonConfirmModal, {
      props: {
        visible: true,
        title: "提交中",
        confirmLabel: "执行",
        loading: true,
      },
    });
    const confirmButton = wrapper
      .findAll("button")
      .find((button) => button.text().includes("执行"))!;
    expect(confirmButton.attributes("disabled")).toBeDefined();
    await confirmButton.trigger("click");
    expect(wrapper.emitted("confirm")).toBeUndefined();
  });
});
