<script setup lang="ts">
import RiCheckLine from "~icons/ri/check-line";

export interface StepItem {
  key: string;
  title: string;
  description?: string;
}

const props = withDefaults(
  defineProps<{
    steps: StepItem[];
    current: number;
    maxReached?: number;
  }>(),
  {
    maxReached: undefined,
  }
);

const emit = defineEmits<{
  (e: "select", index: number): void;
}>();

function stateOf(index: number): "done" | "current" | "todo" {
  if (index < props.current) return "done";
  if (index === props.current) return "current";
  return "todo";
}

function selectable(index: number): boolean {
  const limit = props.maxReached ?? props.current;
  return index !== props.current && index <= limit;
}

function select(index: number) {
  if (!selectable(index)) return;
  emit("select", index);
}
</script>

<template>
  <ol class="sm-steps sm-steps--nav" aria-label="向导步骤">
    <li v-for="(step, index) in steps" :key="step.key" class="sm-steps-item">
      <button
        type="button"
        class="sm-steps-button"
        :class="[`sm-steps-button--${stateOf(index)}`, index === current ? 'sm-steps-button--active' : '']"
        :aria-current="index === current ? 'step' : undefined"
        :disabled="!selectable(index)"
        @click="select(index)"
      >
        <span class="sm-steps-index" aria-hidden="true">
          <RiCheckLine v-if="stateOf(index) === 'done'" />
          <template v-else>{{ index + 1 }}</template>
        </span>
        <span class="sm-steps-text">
          <span class="sm-steps-title">{{ step.title }}</span>
          <span v-if="step.description" class="sm-steps-desc">{{ step.description }}</span>
        </span>
      </button>
    </li>
  </ol>
</template>
