<script setup lang="ts">
import { computed } from "vue";
import type { JobDetail } from "@/api/types";
import { buildJobSteps } from "@/utils/jobStatus";
import RiCheckLine from "~icons/ri/check-line";

const props = defineProps<{
  job: JobDetail;
}>();

const steps = computed(() => buildJobSteps(props.job));

function isCurrent(state: string): boolean {
  return state === "active" || state === "waiting" || state === "action";
}
</script>

<template>
  <ol class="sm-flow" aria-label="任务流程" data-testid="job-phase-stepper">
    <li
      v-for="(step, index) in steps"
      :key="step.key"
      class="sm-flow-step"
      :class="`sm-flow-step--${step.state}`"
      :data-flow-step="step.key"
      :data-flow-state="step.state"
      :aria-current="isCurrent(step.state) ? 'step' : undefined"
    >
      <span class="sm-flow-index" aria-hidden="true">
        <RiCheckLine v-if="step.state === 'done'" />
        <template v-else>{{ index + 1 }}</template>
      </span>
      <span class="sm-flow-text">
        <span class="sm-flow-title">{{ step.title }}</span>
        <span v-if="step.note" class="sm-flow-note">{{ step.note }}</span>
        <span
          v-else-if="step.state === 'waiting' || step.state === 'action'"
          class="sm-flow-note"
        >
          等待处理
        </span>
      </span>
    </li>
  </ol>
</template>
