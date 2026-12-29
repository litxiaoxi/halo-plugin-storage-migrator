import { defineComponent, h, type PropType } from "vue";
import { toastMock } from "./toast-mock";

const pageShellStub = defineComponent({
  name: "VPageShell",
  setup(_, { slots }) {
    return () =>
      h("div", { "data-stub": "VPageShell" }, [slots.header?.(), slots.default?.()]);
  },
});

const pageHeaderStub = defineComponent({
  name: "VPageHeader",
  props: {
    title: { type: String, default: "" },
    subtitle: { type: String, default: "" },
    loading: Boolean,
    bordered: Boolean,
    sticky: Boolean,
    truncate: Boolean,
  },
  setup(props, { slots }) {
    return () =>
      h("header", { "data-stub": "VPageHeader" }, [
        slots.icon?.(),
        h("h2", {}, slots.title?.() ?? props.title),
        props.subtitle ? h("p", {}, slots.subtitle?.() ?? props.subtitle) : slots.subtitle?.(),
        slots.tags?.(),
        slots.center?.(),
        slots.actions?.(),
      ]);
  },
});

const cardStub = defineComponent({
  name: "VCard",
  props: {
    title: { type: String, default: "" },
    bodyClass: { type: [String, Array], default: undefined },
    bodyStyle: { type: Object, default: undefined },
    flush: Boolean,
    fullHeight: Boolean,
    scrollable: Boolean,
    overflow: String,
    variant: String,
    hoverable: Boolean,
    shadow: String,
    as: String,
  },
  setup(_, { slots }) {
    return () =>
      h("section", { "data-stub": "VCard" }, [
        slots.header?.(),
        slots.title?.(),
        slots.actions?.(),
        slots.toolbar?.(),
        slots.default?.(),
        slots.footer?.(),
      ]);
  },
});

const buttonStub = defineComponent({
  name: "VButton",
  props: {
    color: { type: String, default: undefined },
    type: { type: String, default: undefined },
    variant: { type: String, default: undefined },
    size: { type: String, default: undefined },
    circle: Boolean,
    shape: String,
    ghost: Boolean,
    label: String,
    as: String,
    nativeType: { type: String, default: "button" },
    block: Boolean,
    disabled: Boolean,
    loading: Boolean,
    route: { type: [String, Object], default: undefined },
  },
  emits: ["click"],
  inheritAttrs: false,
  setup(props, { slots, attrs, emit }) {
    return () =>
      h(
        "button",
        {
          ...attrs,
          type: props.nativeType === "submit" ? "submit" : "button",
          disabled: props.disabled || undefined,
          "data-loading": props.loading ? "true" : undefined,
          onClick: (event: MouseEvent) => {
            if (!props.disabled && !props.loading) {
              emit("click", event);
            }
          },
        },
        [slots.icon?.(), slots.default?.()]
      );
  },
});

const tagStub = defineComponent({
  name: "VTag",
  props: {
    color: { type: String, default: "default" },
    theme: String,
    size: String,
    variant: String,
    dot: Boolean,
    rounded: Boolean,
    closable: Boolean,
    disabled: Boolean,
    clickable: Boolean,
    checkable: Boolean,
    checked: Boolean,
    defaultChecked: Boolean,
    maxWidth: String,
    title: { type: String, default: "" },
    customColor: String,
    styles: Object,
  },
  setup(props, { slots }) {
    return () =>
      h(
        "span",
        {
          "data-stub": "VTag",
          "data-color": props.color,
          title: props.title || undefined,
        },
        [slots.leftIcon?.(), slots.default?.(), slots.rightIcon?.()]
      );
  },
});

const modalStub = defineComponent({
  name: "VModal",
  props: {
    visible: { type: Boolean, default: undefined },
    defaultVisible: Boolean,
    title: { type: String, default: "" },
    ariaLabel: String,
    width: { type: [Number, String], default: undefined },
    height: { type: [Number, String], default: undefined },
    fullscreen: Boolean,
    bodyClass: { type: Array, default: undefined },
    mountToBody: Boolean,
    centered: Boolean,
    layerClosable: Boolean,
    closeOnEsc: Boolean,
    showClose: Boolean,
    closeLabel: String,
    beforeClose: Function,
    unmountOnHide: Boolean,
  },
  emits: ["update:visible", "close"],
  setup(props, { slots, emit }) {
    return () => {
      const visible = props.visible === undefined ? true : props.visible;
      if (!visible) return h("div", { "data-stub": "VModal", hidden: true });
      return h("div", { "data-stub": "VModal", role: "dialog", "data-title": props.title }, [
        h("h3", {}, props.title),
        slots.default?.(),
        h("footer", {}, slots.footer?.()),
      ]);
    };
  },
});

const descriptionStub = defineComponent({
  name: "VDescription",
  props: { title: String, columns: Number, layout: String, size: String },
  setup(_, { slots }) {
    return () => h("dl", { "data-stub": "VDescription" }, slots.default?.());
  },
});

const descriptionItemStub = defineComponent({
  name: "VDescriptionItem",
  props: {
    label: { type: String, default: "" },
    content: { type: [String, Number], default: undefined },
    span: Number,
    labelWidth: [String, Number],
    align: String,
  },
  setup(props, { slots }) {
    return () =>
      h("div", { "data-stub": "VDescriptionItem" }, [
        h("dt", {}, props.label),
        h("dd", {}, slots.default?.() ?? props.content),
      ]);
  },
});

const segmentedControlStub = defineComponent({
  name: "VSegmentedControl",
  props: {
    modelValue: { type: [String, Number], default: undefined },
    options: { type: Array as PropType<{ label: string; value: string | number }[]>, default: () => [] },
    size: String,
    ariaLabel: String,
  },
  emits: ["update:modelValue", "change"],
  setup(props, { emit }) {
    return () =>
      h(
        "div",
        { "data-stub": "VSegmentedControl" },
        props.options.map((option) =>
          h(
            "button",
            {
              type: "button",
              "data-value": option.value,
              onClick: () => {
                emit("update:modelValue", option.value);
                emit("change", option.value);
              },
            },
            option.label
          )
        )
      );
  },
});

const spaceStub = defineComponent({
  name: "VSpace",
  setup(_, { slots }) {
    return () => h("div", { "data-stub": "VSpace" }, slots.default?.());
  },
});

const switchStub = defineComponent({
  name: "VSwitch",
  props: {
    modelValue: Boolean,
    disabled: Boolean,
    loading: Boolean,
    label: { type: String, default: "" },
    labelPosition: String,
    name: String,
    required: Boolean,
  },
  emits: ["update:modelValue", "change"],
  inheritAttrs: false,
  setup(props, { attrs, emit }) {
    return () =>
      h("button", {
        ...attrs,
        type: "button",
        role: "switch",
        "aria-checked": props.modelValue ? "true" : "false",
        disabled: props.disabled || undefined,
        onClick: () => {
          if (props.disabled) return;
          emit("update:modelValue", !props.modelValue);
          emit("change", !props.modelValue);
        },
      }, props.label);
  },
});

const loadingStub = defineComponent({
  name: "VLoading",
  props: {
    label: { type: String, default: "" },
    role: String,
    live: String,
  },
  setup(props) {
    return () =>
      h("span", { "data-stub": "VLoading", role: "status" }, props.label);
  },
});

const emptyStub = defineComponent({
  name: "VEmpty",
  props: {
    title: { type: String, default: "" },
    message: { type: String, default: "" },
    image: String,
    imageAlt: String,
    size: String,
    showImage: { type: Boolean, default: true },
    role: String,
    live: String,
  },
  setup(props, { slots }) {
    return () =>
      h("div", { "data-stub": "VEmpty" }, [
        slots.image?.(),
        h("p", {}, slots.title?.() ?? props.title),
        props.message || slots.message ? h("p", {}, slots.message?.() ?? props.message) : null,
        slots.actions?.(),
      ]);
  },
});

const paginationStub = defineComponent({
  name: "VPagination",
  props: {
    page: { type: Number, default: 1 },
    size: { type: Number, default: 20 },
    total: { type: Number, default: 0 },
    sizeOptions: { type: Array as PropType<number[]>, default: undefined },
    showTotal: Boolean,
    pageLabel: String,
    sizeLabel: String,
    totalLabel: String,
    prevLabel: String,
    nextLabel: String,
  },
  emits: ["change", "update:page", "update:size"],
  setup(props) {
    return () =>
      h("div", {
        "data-stub": "VPagination",
        "data-page": props.page,
        "data-size": props.size,
        "data-total": props.total,
      });
  },
});

const entityContainerStub = defineComponent({
  name: "VEntityContainer",
  setup(_, { slots }) {
    return () => h("div", { "data-stub": "VEntityContainer" }, slots.default?.());
  },
});

const entityStub = defineComponent({
  name: "VEntity",
  props: { isSelected: Boolean },
  inheritAttrs: false,
  setup(props, { slots, attrs }) {
    return () =>
      h(
        "div",
        {
          ...attrs,
          "data-stub": "VEntity",
          "data-selected": props.isSelected ? "true" : undefined,
        },
        [
          slots.prepend?.(),
          slots.checkbox?.(),
          slots.start?.(),
          slots.end?.(),
          slots.default?.(),
          slots.dropdownItems?.(),
          slots.footer?.(),
        ]
      );
  },
});

const entityFieldStub = defineComponent({
  name: "VEntityField",
  props: {
    title: String,
    description: String,
    route: [String, Object],
    width: [String, Number],
    maxWidth: [String, Number],
  },
  emits: ["click"],
  setup(props, { slots, emit }) {
    return () =>
      h("div", { "data-stub": "VEntityField", onClick: (event: MouseEvent) => emit("click", event) }, [
        slots.title?.() ?? props.title,
        slots.extra?.(),
        slots.description?.() ?? props.description,
      ]);
  },
});

const alertStub = defineComponent({
  name: "VAlert",
  props: {
    color: String,
    type: String,
    title: String,
    description: String,
    variant: String,
    closable: Boolean,
    role: String,
    live: String,
  },
  setup(props, { slots }) {
    return () =>
      h("div", { "data-stub": "VAlert" }, [
        slots.icon?.(),
        slots.title?.(),
        slots.description?.(),
        slots.actions?.(),
        props.title || props.description,
        slots.default?.(),
      ]);
  },
});

export const Toast = toastMock;

export const VPageShell = pageShellStub;
export const VPageHeader = pageHeaderStub;
export const VCard = cardStub;
export const VButton = buttonStub;
export const VTag = tagStub;
export const VModal = modalStub;
export const VDescription = descriptionStub;
export const VDescriptionItem = descriptionItemStub;
export const VSegmentedControl = segmentedControlStub;
export const VSpace = spaceStub;
export const VSwitch = switchStub;
export const VLoading = loadingStub;
export const VEmpty = emptyStub;
export const VPagination = paginationStub;
export const VEntity = entityStub;
export const VEntityContainer = entityContainerStub;
export const VEntityField = entityFieldStub;
export const VAlert = alertStub;
