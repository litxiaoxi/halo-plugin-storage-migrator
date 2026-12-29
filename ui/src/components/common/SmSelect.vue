<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, useId, watch } from "vue";
import RiArrowDownSLine from "~icons/ri/arrow-down-s-line";

export interface SmSelectOption {
  value: string;
  label: string;
  disabled?: boolean;
}

const props = withDefaults(
  defineProps<{
    modelValue: string;
    options: SmSelectOption[];
    id?: string;
    testId?: string;
    disabled?: boolean;
    placeholder?: string;
    /** 当前值为空字符串时以占位色显示，用于“请选择”类下拉框 */
    mutedEmpty?: boolean;
  }>(),
  {
    id: undefined,
    testId: undefined,
    disabled: false,
    placeholder: "请选择",
    mutedEmpty: false,
  }
);

const emit = defineEmits<{
  (e: "update:modelValue", value: string): void;
  (e: "change", value: string): void;
}>();

const listboxId = `sm-select-listbox-${useId()}`;
const open = ref(false);
const activeIndex = ref(-1);
const triggerRef = ref<HTMLButtonElement | null>(null);
const popoverRef = ref<HTMLDivElement | null>(null);
const popoverStyle = ref<Record<string, string>>({});

const selectedOption = computed(() =>
  props.options.find((option) => option.value === props.modelValue)
);

const displayLabel = computed(() => selectedOption.value?.label ?? props.placeholder);

const isPlaceholder = computed(
  () =>
    !selectedOption.value ||
    (props.mutedEmpty && props.modelValue === "")
);

function firstEnabledIndex(): number {
  return props.options.findIndex((option) => !option.disabled);
}

function updatePosition() {
  const el = triggerRef.value;
  if (!el) return;
  const rect = el.getBoundingClientRect();
  const gap = 4;
  const margin = 8;
  const availableBelow = window.innerHeight - rect.bottom - margin - gap;
  const availableAbove = rect.top - margin - gap;
  const preferUp = availableBelow < 180 && availableAbove > availableBelow;
  const maxHeight = Math.min(288, Math.max(120, preferUp ? availableAbove : availableBelow));
  const width = Math.min(Math.max(rect.width, 140), window.innerWidth - margin * 2);
  const left = Math.min(Math.max(rect.left, margin), window.innerWidth - width - margin);
  popoverStyle.value = preferUp
    ? {
        left: `${left}px`,
        width: `${width}px`,
        maxHeight: `${maxHeight}px`,
        bottom: `${window.innerHeight - rect.top + gap}px`,
      }
    : {
        left: `${left}px`,
        width: `${width}px`,
        maxHeight: `${maxHeight}px`,
        top: `${rect.bottom + gap}px`,
      };
}

function scrollActiveIntoView() {
  if (activeIndex.value < 0) return;
  const node = popoverRef.value?.querySelector<HTMLElement>(
    `[data-index="${activeIndex.value}"]`
  );
  node?.scrollIntoView({ block: "nearest" });
}

function onDocumentMousedown(event: MouseEvent) {
  const target = event.target as Node | null;
  if (!target) return;
  if (triggerRef.value?.contains(target) || popoverRef.value?.contains(target)) return;
  closeList();
}

function onViewportChange() {
  updatePosition();
}

function openList() {
  if (props.disabled || open.value) return;
  const selectedIndex = props.options.findIndex(
    (option) => option.value === props.modelValue && !option.disabled
  );
  activeIndex.value = selectedIndex >= 0 ? selectedIndex : firstEnabledIndex();
  open.value = true;
  updatePosition();
  document.addEventListener("mousedown", onDocumentMousedown, true);
  window.addEventListener("resize", onViewportChange);
  window.addEventListener("scroll", onViewportChange, true);
  nextTick(() => {
    updatePosition();
    scrollActiveIntoView();
  });
}

function closeList(restoreFocus = false) {
  if (!open.value) return;
  open.value = false;
  activeIndex.value = -1;
  document.removeEventListener("mousedown", onDocumentMousedown, true);
  window.removeEventListener("resize", onViewportChange);
  window.removeEventListener("scroll", onViewportChange, true);
  if (restoreFocus) {
    triggerRef.value?.focus();
  }
}

function toggleList() {
  if (open.value) {
    closeList();
  } else {
    openList();
  }
}

function moveActive(step: number) {
  const total = props.options.length;
  if (total === 0) return;
  let next = activeIndex.value;
  for (let i = 0; i < total; i += 1) {
    next = (next + step + total) % total;
    if (!props.options[next]?.disabled) {
      activeIndex.value = next;
      scrollActiveIntoView();
      return;
    }
  }
}

function choose(option: SmSelectOption) {
  if (option.disabled) return;
  if (option.value !== props.modelValue) {
    emit("update:modelValue", option.value);
    emit("change", option.value);
  }
  closeList(true);
}

function onTriggerClick() {
  toggleList();
}

function onTriggerKeydown(event: KeyboardEvent) {
  if (props.disabled) return;
  switch (event.key) {
    case "ArrowDown":
      event.preventDefault();
      if (!open.value) {
        openList();
      } else {
        moveActive(1);
      }
      break;
    case "ArrowUp":
      event.preventDefault();
      if (!open.value) {
        openList();
      } else {
        moveActive(-1);
      }
      break;
    case "Home":
      if (open.value) {
        event.preventDefault();
        activeIndex.value = firstEnabledIndex();
        scrollActiveIntoView();
      }
      break;
    case "End":
      if (open.value) {
        event.preventDefault();
        for (let i = props.options.length - 1; i >= 0; i -= 1) {
          if (!props.options[i]?.disabled) {
            activeIndex.value = i;
            scrollActiveIntoView();
            break;
          }
        }
      }
      break;
    case "Enter":
    case " ":
      event.preventDefault();
      if (open.value) {
        const option = props.options[activeIndex.value];
        if (option) choose(option);
      } else {
        openList();
      }
      break;
    case "Escape":
      if (open.value) {
        event.preventDefault();
        closeList();
      }
      break;
    case "Tab":
      closeList();
      break;
  }
}

function onNativeChange(event: Event) {
  const value = (event.target as HTMLSelectElement).value;
  emit("update:modelValue", value);
  emit("change", value);
}

watch(
  () => props.disabled,
  (disabled) => {
    if (disabled) closeList();
  }
);

onBeforeUnmount(() => {
  closeList();
});
</script>

<template>
  <div class="sm-select-wrap">
    <button
      ref="triggerRef"
      :id="id"
      type="button"
      class="sm-select-trigger"
      :class="{ 'sm-select-trigger--placeholder': isPlaceholder }"
      :disabled="disabled"
      role="combobox"
      aria-haspopup="listbox"
      :aria-expanded="open ? 'true' : 'false'"
      :aria-controls="open ? listboxId : undefined"
      :aria-activedescendant="open ? `${listboxId}-option-${activeIndex}` : undefined"
      @click="onTriggerClick"
      @keydown="onTriggerKeydown"
    >
      <span class="sm-select-value">{{ displayLabel }}</span>
      <RiArrowDownSLine class="sm-select-trigger-icon" aria-hidden="true" />
    </button>

    <!-- 保留原生 select 以兼容表单语义与自动化测试（通过 change 事件同步） -->
    <select
      class="sm-select-native"
      :value="modelValue"
      :disabled="disabled"
      :data-testid="testId"
      tabindex="-1"
      aria-hidden="true"
      @change="onNativeChange"
    >
      <option
        v-for="option in options"
        :key="option.value"
        :value="option.value"
        :disabled="option.disabled"
      >
        {{ option.label }}
      </option>
    </select>

    <Teleport to="body">
      <div
        v-if="open"
        :id="listboxId"
        ref="popoverRef"
        class="sm-select-popover"
        :style="popoverStyle"
        role="listbox"
        @mousedown.prevent
      >
        <div
          v-for="(option, index) in options"
          :id="`${listboxId}-option-${index}`"
          :key="option.value"
          :data-index="index"
          class="sm-select-option"
          :class="{
            'sm-select-option--active': index === activeIndex,
            'sm-select-option--selected': option.value === modelValue,
            'sm-select-option--disabled': option.disabled,
          }"
          role="option"
          :aria-selected="option.value === modelValue ? 'true' : 'false'"
          :aria-disabled="option.disabled ? 'true' : undefined"
          :title="option.label"
          @mouseenter="!option.disabled && (activeIndex = index)"
          @click="choose(option)"
        >
          <span class="sm-select-option-label">{{ option.label }}</span>
        </div>
      </div>
    </Teleport>
  </div>
</template>
