<script setup lang="ts">
import { VEmpty } from "@halo-dev/components";

withDefaults(
  defineProps<{
    title?: string;
    message?: string;
    showImage?: boolean;
  }>(),
  {
    title: "暂无数据",
    message: "",
    showImage: true,
  }
);
</script>

<template>
  <div class="sm-state">
    <VEmpty :title="title" :message="message" :show-image="showImage">
      <template v-if="$slots.default" #actions>
        <slot />
      </template>
    </VEmpty>
  </div>
</template>
