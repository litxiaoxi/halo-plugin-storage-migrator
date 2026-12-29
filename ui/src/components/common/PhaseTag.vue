<script setup lang="ts">
import { VTag } from "@halo-dev/components";
import { computed } from "vue";
import type { JobPhase } from "@/api/types";
import { phaseMeta } from "@/utils/phase";

const props = withDefaults(
  defineProps<{
    phase?: JobPhase | string | null;
    showMarker?: boolean;
  }>(),
  {
    phase: null,
    showMarker: true,
  }
);

const meta = computed(() => phaseMeta(props.phase));
</script>

<template>
  <span class="inline-flex flex-wrap items-center gap-1.5">
    <VTag :color="meta.color" variant="soft" size="sm" data-phase-tag>
      {{ meta.label }}
    </VTag>
    <VTag
      v-if="showMarker && meta.marker"
      :color="meta.marker.color"
      variant="soft"
      size="sm"
      :dot="meta.marker.label === '进行中'"
      :title="meta.marker.description"
      data-phase-marker
    >
      {{ meta.marker.label }}
    </VTag>
  </span>
</template>
