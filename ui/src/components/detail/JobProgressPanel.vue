<script setup lang="ts">
import { VTag } from "@halo-dev/components";
import { computed } from "vue";
import type { JobDetail, ProgressSnapshot } from "@/api/types";
import { formatBytes } from "@/utils/format";
import { formatEta, formatPercent, formatSpeed } from "@/utils/detail";

const props = defineProps<{
  job: JobDetail;
  progress: ProgressSnapshot | null;
}>();

const available = computed(() => props.progress?.available === true);

const paused = computed(() => props.job.phase === "PAUSED" || props.progress?.paused === true);

const pauseRequested = computed(
  () => props.job.pauseRequested || props.progress?.pauseRequested === true
);

const counts = computed(() => {
  if (available.value && props.progress?.items) {
    const source = props.progress.items;
    return {
      total: source.total ?? 0,
      completed: source.completed ?? 0,
      succeeded: source.succeeded ?? 0,
      failed: source.failed ?? 0,
      abandoned: source.abandoned ?? 0,
      inProgress: source.inProgress ?? 0,
    };
  }
  const total = props.job.attachmentCount ?? props.job.items?.length ?? 0;
  const succeeded = props.job.transferredCount ?? 0;
  const failed = props.job.failedCount ?? 0;
  const abandoned = props.job.abandonedCount ?? 0;
  const completed = succeeded + failed + abandoned;
  return {
    total,
    completed,
    succeeded,
    failed,
    abandoned,
    inProgress: Math.max(0, total - completed),
  };
});

const progressView = computed(() => {
  const liveBytes = available.value ? props.progress?.bytes : undefined;
  const rawTotal = liveBytes?.totalBytes ?? props.job.totalBytes;
  const totalBytes = rawTotal === null || rawTotal === undefined ? undefined : rawTotal;
  const transferredBytes = liveBytes?.transferredBytes ?? props.job.transferredBytes ?? 0;
  const basis = liveBytes?.percentBasis || (totalBytes && totalBytes > 0 ? "BYTES" : "ITEMS");
  const byItems = basis === "ITEMS" || !totalBytes || totalBytes <= 0;

  let percent = liveBytes?.percent;
  if (percent === null || percent === undefined) {
    if (byItems) {
      percent = counts.value.total > 0 ? (counts.value.completed / counts.value.total) * 100 : 0;
    } else {
      percent = totalBytes > 0 ? (transferredBytes / totalBytes) * 100 : 0;
    }
  }
  const clamped = Math.max(0, Math.min(100, percent));

  return {
    byItems,
    totalBytes,
    transferredBytes,
    percent: clamped,
    percentBasisLabel: byItems ? "大小未知，按项数估算" : "按字节统计",
  };
});

const statusLabel = computed(() => {
  if (!available.value) return "持久化计数";
  if (paused.value) return "已暂停";
  if (pauseRequested.value) return "正在暂停，等待在途上传结束";
  return "正在转存";
});

const statusColor = computed(() => {
  if (!available.value) return "neutral";
  if (paused.value || pauseRequested.value) return "warning";
  return "primary";
});

const speedValue = computed(() => {
  if (!available.value) return null;
  if (paused.value) return 0;
  return props.progress?.speedBytesPerSecond ?? 0;
});

const showEta = computed(
  () =>
    available.value &&
    !paused.value &&
    (props.progress?.speedBytesPerSecond ?? 0) > 0 &&
    props.progress?.etaSeconds !== null &&
    props.progress?.etaSeconds !== undefined
);
</script>

<template>
  <section class="sm-panel sm-panel--plain sm-detail-section" data-testid="progress-panel">
    <div class="sm-detail-section-head">
      <div class="min-w-0">
        <h3 class="sm-panel-title">实时转存进度</h3>
        <p class="sm-panel-desc">
          约每秒刷新；离开转存阶段后不再展示实时速度，仅保留持久化计数。
        </p>
      </div>
      <VTag :color="statusColor" variant="soft" size="sm" data-testid="progress-status">
        {{ statusLabel }}
      </VTag>
    </div>

    <div
      v-if="pauseRequested && !paused"
      class="sm-notice sm-notice--warning"
      role="status"
      data-testid="pause-requested-notice"
    >
      <span class="sm-notice-dot" aria-hidden="true"></span>
      <span>正在暂停，等待在途上传结束；在途项完成后任务将进入「已暂停」。</span>
    </div>

    <div class="flex flex-col gap-2">
      <div class="flex flex-wrap items-center justify-between gap-2 text-xs text-foreground-secondary">
        <span data-testid="progress-bytes-label">
          <template v-if="progressView.byItems">
            已完成 {{ counts.completed }} / {{ counts.total }} 项（{{ formatPercent(progressView.percent) }}）
          </template>
          <template v-else>
            已传 {{ formatBytes(progressView.transferredBytes) }} /
            {{ formatBytes(progressView.totalBytes) }}（{{ formatPercent(progressView.percent) }}）
          </template>
        </span>
        <span class="text-foreground-muted">{{ progressView.percentBasisLabel }}</span>
      </div>
    </div>

    <div class="grid grid-cols-2 gap-2 sm:grid-cols-3 lg:grid-cols-6" data-testid="progress-counts">
      <div class="sm-stat">
        <span class="sm-stat-label">总项数</span>
        <span class="sm-stat-value">{{ counts.total }}</span>
      </div>
      <div class="sm-stat">
        <span class="sm-stat-label">已完成</span>
        <span class="sm-stat-value">{{ counts.completed }}</span>
      </div>
      <div class="sm-stat">
        <span class="sm-stat-label">成功</span>
        <span class="sm-stat-value">{{ counts.succeeded }}</span>
      </div>
      <div class="sm-stat">
        <span class="sm-stat-label">失败</span>
        <span class="sm-stat-value" :class="counts.failed > 0 ? 'text-danger' : ''">
          {{ counts.failed }}
        </span>
      </div>
      <div class="sm-stat">
        <span class="sm-stat-label">已放弃</span>
        <span class="sm-stat-value">{{ counts.abandoned }}</span>
      </div>
      <div class="sm-stat">
        <span class="sm-stat-label">在途</span>
        <span class="sm-stat-value">{{ counts.inProgress }}</span>
      </div>
    </div>

    <div
      v-if="available"
      class="sm-detail-meta"
      data-testid="progress-speed"
    >
      <span v-if="paused" class="font-medium text-foreground">已暂停 · 速度 0 B/s</span>
      <template v-else>
        <span>聚合网速 {{ formatSpeed(speedValue) }}</span>
        <span v-if="showEta" data-testid="progress-eta">
          · 预计剩余 {{ formatEta(progress?.etaSeconds) }}
        </span>
      </template>
    </div>
    <div v-else class="sm-detail-meta" data-testid="progress-fallback-note">
      实时进度暂不可用，已回退展示任务持久化计数并隐藏速度。
    </div>
  </section>
</template>
