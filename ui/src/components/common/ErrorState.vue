<script setup lang="ts">
import { VButton } from "@halo-dev/components";
import RiErrorWarningLine from "~icons/ri/error-warning-line";

withDefaults(
  defineProps<{
    title?: string;
    message?: string;
    retryable?: boolean;
    retryLabel?: string;
  }>(),
  {
    title: "加载失败",
    message: "请稍后重试",
    retryable: true,
    retryLabel: "重试",
  }
);

defineEmits<{
  (e: "retry"): void;
}>();
</script>

<template>
  <div class="sm-state sm-state--error" role="alert">
    <RiErrorWarningLine class="sm-state-icon text-danger" aria-hidden="true" />
    <p class="sm-state-title">{{ title }}</p>
    <p v-if="message" class="sm-state-text">{{ message }}</p>
    <div v-if="$slots.default" class="sm-state-details">
      <slot />
    </div>
    <div v-if="retryable" class="sm-state-actions">
      <VButton size="sm" @click="$emit('retry')">{{ retryLabel }}</VButton>
    </div>
  </div>
</template>
