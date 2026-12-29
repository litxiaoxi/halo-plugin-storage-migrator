<script setup lang="ts">
import { VLoading } from "@halo-dev/components";

withDefaults(
  defineProps<{
    label?: string;
    compact?: boolean;
  }>(),
  {
    label: "加载中…",
    compact: false,
  }
);
</script>

<template>
  <div class="sm-state" :class="compact ? 'sm-state--compact' : ''" role="status" aria-live="polite">
    <VLoading :label="label" />
    <p class="sm-state-text">{{ label }}</p>
  </div>
</template>
