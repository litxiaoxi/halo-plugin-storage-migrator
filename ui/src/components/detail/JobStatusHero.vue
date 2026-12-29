<script setup lang="ts">
import { VButton } from "@halo-dev/components";
import { computed, type Component } from "vue";
import type { JobDetail, ProgressSnapshot } from "@/api/types";
import { buildJobStatus, type StatusActionKind, type StatusTone } from "@/utils/jobStatus";
import RiCheckboxCircleLine from "~icons/ri/checkbox-circle-line";
import RiErrorWarningLine from "~icons/ri/error-warning-line";
import RiInformationLine from "~icons/ri/information-line";
import RiLoader4Line from "~icons/ri/loader-4-line";
import RiNotification3Line from "~icons/ri/notification-3-line";

const props = defineProps<{
  job: JobDetail;
  progress: ProgressSnapshot | null;
}>();

const emit = defineEmits<{
  (e: "action", kind: StatusActionKind): void;
}>();

const status = computed(() => buildJobStatus(props.job, props.progress));

const TONE_ICON: Record<StatusTone, Component> = {
  action: RiNotification3Line,
  waiting: RiNotification3Line,
  running: RiLoader4Line,
  success: RiCheckboxCircleLine,
  danger: RiErrorWarningLine,
  neutral: RiInformationLine,
};

const statusIcon = computed(() => TONE_ICON[status.value.tone] ?? RiInformationLine);

const progressFillClass = computed(() => {
  const fill = status.value.progress?.fill;
  if (fill === "warning") return "sm-progress-fill--warning";
  if (fill === "danger") return "sm-progress-fill--danger";
  if (fill === "muted") return "sm-progress-fill--muted";
  return "";
});

function onAction() {
  const action = status.value.action;
  if (action) {
    emit("action", action.kind);
  }
}
</script>

<template>
  <section
    class="sm-status-hero"
    :class="[`sm-status-hero--${status.tone}`, { 'sm-status-hero--pulse': status.spinning }]"
    :data-status-tone="status.tone"
    data-testid="job-status-hero"
    role="status"
  >
    <div class="sm-status-hero-body">
      <span class="sm-status-hero-icon" aria-hidden="true">
        <component :is="statusIcon" />
      </span>
      <div class="sm-status-hero-content">
        <div class="sm-status-hero-eyebrow" data-testid="status-eyebrow">
          <span v-if="status.spinning" class="sm-status-hero-pulse" aria-hidden="true"></span>
          <span>{{ status.eyebrow }}</span>
        </div>
        <h3 class="sm-status-hero-title" data-testid="status-title">{{ status.title }}</h3>
        <p class="sm-status-hero-desc" data-testid="status-description">
          {{ status.description }}
        </p>

        <div v-if="status.stats.length > 0" class="sm-status-stats" data-testid="status-stats">
          <div v-for="stat in status.stats" :key="stat.label" class="sm-status-stat">
            <span class="sm-status-stat-label">{{ stat.label }}</span>
            <span
              class="sm-status-stat-value"
              :class="stat.tone && stat.tone !== 'default' ? `sm-status-stat-value--${stat.tone}` : ''"
            >
              {{ stat.value }}
            </span>
          </div>
        </div>

        <div v-if="status.action" class="sm-status-hero-actions">
          <VButton color="primary" data-testid="hero-primary-action" @click="onAction">
            {{ status.action.label }}
          </VButton>
        </div>
      </div>
    </div>

    <div v-if="status.progress" class="sm-status-hero-progress" data-testid="status-progress">
      <div
        class="sm-progress-track"
        role="progressbar"
        :aria-label="status.title"
        aria-valuemin="0"
        aria-valuemax="100"
        :aria-valuenow="Math.round(status.progress.percent)"
        :aria-valuetext="status.progress.label"
        data-testid="progress-bar"
      >
        <div
          class="sm-progress-fill"
          :class="progressFillClass"
          :style="{ width: `${status.progress.percent}%` }"
        ></div>
      </div>
      <span class="sm-status-progress-label">{{ status.progress.label }}</span>
    </div>
  </section>
</template>
