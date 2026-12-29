<script setup lang="ts">
import { VButton, VTag, VPagination } from "@halo-dev/components";
import { computed } from "vue";
import type { MigrationApiError } from "@/api/errors";
import type {
  ItemDetail,
  JobDetail,
  ProgressActiveItem,
  ProgressSnapshot,
  UploadState,
} from "@/api/types";
import LoadingState from "@/components/common/LoadingState.vue";
import RiArrowDownSLine from "~icons/ri/arrow-down-s-line";
import RiArrowUpSLine from "~icons/ri/arrow-up-s-line";
import {
  actionKey,
  canForceFinalizeItem,
  formatPercent,
  formatSpeed,
  isItemAbandonPhase,
  isItemRetryPhase,
  oldCleanupMeta,
  safeLink,
  sourceCheckMeta,
  targetCleanupMeta,
  uploadMeta,
  verifyMeta,
} from "@/utils/detail";
import { formatBytes, formatDateTime } from "@/utils/format";
import { DEFAULT_PAGE_SIZE_OPTIONS } from "@/utils/pagination";

const props = withDefaults(
  defineProps<{
    job: JobDetail;
    items: ItemDetail[];
    total: number;
    page: number;
    size: number;
    loading?: boolean;
    error?: MigrationApiError | null;
    progress: ProgressSnapshot | null;
    actionLoading: string | null;
    open?: boolean;
  }>(),
  {
    loading: false,
    error: null,
    open: true,
  }
);

const emit = defineEmits<{
  (e: "retry", item: ItemDetail): void;
  (e: "abandon", item: ItemDetail): void;
  (e: "retry-all"): void;
  (e: "abandon-all"): void;
  (e: "force-finalize", item: ItemDetail): void;
  (e: "page-change", payload: { page: number; size: number }): void;
  (e: "reload"): void;
  (e: "update:open", value: boolean): void;
}>();

const items = computed(() => props.items ?? []);

const activeMap = computed(() => {
  const map = new Map<string, ProgressActiveItem>();
  if (props.progress?.available) {
    for (const active of props.progress.activeItems ?? []) {
      map.set(active.itemName, active);
    }
  }
  return map;
});

function activeItem(itemName: string): ProgressActiveItem | undefined {
  return activeMap.value.get(itemName);
}

function oldLabel(item: ItemDetail): string {
  return item.sourceSnapshot?.displayName || item.attachmentName || item.name;
}

function oldPermalink(item: ItemDetail): string | undefined {
  return safeLink(item.sourceSnapshot?.permalink);
}

function newPermalink(item: ItemDetail): string | undefined {
  return safeLink(item.newPermalink);
}

function hasInFlightState(item: ItemDetail): boolean {
  const state: UploadState = item.uploadState;
  return state === "UPLOADING" || state === "UPLOADED" || state === "VERIFYING";
}

function showItemProgress(item: ItemDetail): boolean {
  if (activeItem(item.name)) return true;
  return hasInFlightState(item) && !!item.totalBytes && item.totalBytes > 0;
}

function itemProgressPercent(item: ItemDetail): number {
  const active = activeItem(item.name);
  if (active?.percent !== null && active?.percent !== undefined) {
    return Math.max(0, Math.min(100, active.percent));
  }
  const transferred = active?.bytesTransferred ?? item.bytesTransferred ?? 0;
  const total = active?.totalBytes ?? item.totalBytes;
  if (!total || total <= 0) return 0;
  return Math.max(0, Math.min(100, (transferred / total) * 100));
}

function itemTransferredBytes(item: ItemDetail): number {
  const active = activeItem(item.name);
  return active?.bytesTransferred ?? item.bytesTransferred ?? 0;
}

function itemTotalBytes(item: ItemDetail): number | undefined {
  const active = activeItem(item.name);
  const total = active?.totalBytes ?? item.totalBytes;
  return total === null || total === undefined ? undefined : total;
}

function itemSpeed(item: ItemDetail): number {
  return activeItem(item.name)?.speedBytesPerSecond ?? 0;
}

function showRetry(item: ItemDetail): boolean {
  return (
    item.uploadState === "FAILED" &&
    (isItemRetryPhase(props.job.phase) || props.job.phase === "PAUSED")
  );
}

function retryDisabled(item: ItemDetail): boolean {
  return props.job.phase === "PAUSED" || !!props.actionLoading;
}

function retryAllDisabled(): boolean {
  return props.job.phase === "PAUSED" || !!props.actionLoading;
}

function showAbandon(item: ItemDetail): boolean {
  return item.uploadState === "FAILED" && isItemAbandonPhase(props.job.phase);
}

const showRetryAll = computed(
  () =>
    props.job.failedCount > 0 &&
    (isItemRetryPhase(props.job.phase) || props.job.phase === "PAUSED")
);

const showAbandonAll = computed(
  () => props.job.failedCount > 0 && isItemAbandonPhase(props.job.phase)
);

function showOldCleanup(item: ItemDetail): boolean {
  return !!item.oldAttachmentCleanupState;
}

function showTargetCleanup(item: ItemDetail): boolean {
  return !!item.targetCleanupState && item.targetCleanupState !== "NONE";
}

function showForceFinalize(item: ItemDetail): boolean {
  return canForceFinalizeItem(item);
}

function isActionLoading(prefix: string, item: ItemDetail): boolean {
  return props.actionLoading === actionKey(prefix, item.name);
}

function sourceCheckTag(item: ItemDetail) {
  if (!item.sourceCheck) return null;
  return sourceCheckMeta(item.sourceCheck.status);
}

</script>

<template>
  <section class="sm-detail-section" data-testid="items-panel">
    <div class="sm-detail-section-head">
      <div class="min-w-0">
        <h3 class="sm-panel-title">附件项</h3>
        <p class="sm-panel-desc">
          旧附件 → 新附件对照、转存与校验状态、源附件检查、清理状态及单项操作。
        </p>
      </div>
      <div class="flex flex-wrap items-center gap-2">
        <div class="sm-chip-row">
          <span class="sm-chip">共 {{ total }} 项</span>
          <span class="sm-chip">成功 {{ job.transferredCount }}</span>
          <span class="sm-chip" :class="job.failedCount > 0 ? 'text-danger' : ''">
            失败 {{ job.failedCount }}
          </span>
          <span class="sm-chip">已放弃 {{ job.abandonedCount }}</span>
        </div>
        <VButton
          v-if="showRetryAll"
          size="sm"
          variant="outline"
          :disabled="retryAllDisabled()"
          :loading="actionLoading === 'items-retry-all'"
          :title="job.phase === 'PAUSED' ? '任务已暂停，请先继续任务后再重试失败项' : undefined"
          data-testid="retry-all-failed"
          @click="emit('retry-all')"
        >
          全部重试
        </VButton>
        <VButton
          v-if="showAbandonAll"
          size="sm"
          color="danger"
          variant="soft"
          :disabled="!!actionLoading"
          :loading="actionLoading === 'items-abandon-all'"
          data-testid="abandon-all-failed"
          @click="emit('abandon-all')"
        >
          全部放弃
        </VButton>
        <VButton
          size="sm"
          variant="outline"
          :aria-expanded="open"
          data-testid="items-toggle"
          @click="emit('update:open', !open)"
        >
          <template #icon>
            <RiArrowUpSLine v-if="open" />
            <RiArrowDownSLine v-else />
          </template>
          {{ open ? "收起" : "展开" }}
        </VButton>
      </div>
    </div>

    <div v-show="open" class="sm-collapse-body">
    <LoadingState v-if="loading && items.length === 0" compact label="正在加载附件项…" />

    <div
      v-else-if="error && items.length === 0"
      class="sm-notice sm-notice--danger"
      role="alert"
      data-testid="items-error"
    >
      <span class="sm-notice-dot" aria-hidden="true"></span>
      <div class="flex min-w-0 flex-1 flex-col gap-1">
        <span class="font-medium text-foreground">附件项加载失败</span>
        <span>{{ error.message }}</span>
      </div>
      <VButton size="sm" variant="outline" @click="emit('reload')">重试</VButton>
    </div>

    <div
      v-else-if="items.length === 0"
      class="text-xs text-foreground-muted"
      data-testid="items-empty"
    >
      暂无附件项。
    </div>

    <div
      v-if="error && items.length > 0"
      class="sm-notice sm-notice--danger"
      role="alert"
    >
      <span class="sm-notice-dot" aria-hidden="true"></span>
      <div class="flex min-w-0 flex-1 flex-col gap-1">
        <span class="font-medium text-foreground">刷新附件项失败</span>
        <span>{{ error.message }}</span>
      </div>
      <VButton size="sm" variant="outline" @click="emit('reload')">重试</VButton>
    </div>

    <ul v-if="items.length > 0" class="sm-list">
      <li
        v-for="item in items"
        :key="item.name"
        class="sm-detail-item"
        :class="{ 'sm-detail-item--danger': item.uploadState === 'FAILED' }"
        :data-item-name="item.name"
        :data-upload-state="item.uploadState"
        data-testid="item-row"
      >
        <div class="sm-detail-item-head">
          <span class="font-medium text-foreground">{{ oldLabel(item) }}</span>
          <span class="sm-mono text-foreground-muted">{{ item.attachmentName }}</span>
          <VTag
            :color="uploadMeta(item.uploadState).color"
            variant="soft"
            size="sm"
            data-testid="item-upload-state"
          >
            {{ uploadMeta(item.uploadState).label }}
          </VTag>
          <VTag
            v-if="item.verifyStatus"
            :color="verifyMeta(item.verifyStatus).color"
            variant="soft"
            size="sm"
            :title="item.verifyError || undefined"
            data-testid="item-verify-status"
          >
            {{ verifyMeta(item.verifyStatus).label }}
          </VTag>
          <VTag
            v-if="item.sourceCheck"
            :color="sourceCheckTag(item)?.color"
            variant="soft"
            size="sm"
            data-testid="item-source-check"
          >
            {{ sourceCheckTag(item)?.label }}
            <template v-if="(item.sourceCheck.changedFields || []).length > 0">
              （{{ item.sourceCheck.changedFields.join("、") }}）
            </template>
          </VTag>
          <VTag
            v-if="showOldCleanup(item)"
            :color="oldCleanupMeta(item.oldAttachmentCleanupState).color"
            variant="soft"
            size="sm"
            data-testid="item-old-cleanup-state"
          >
            {{ oldCleanupMeta(item.oldAttachmentCleanupState).label }}
          </VTag>
          <VTag
            v-if="showTargetCleanup(item)"
            :color="targetCleanupMeta(item.targetCleanupState).color"
            variant="soft"
            size="sm"
            data-testid="item-target-cleanup-state"
          >
            {{ targetCleanupMeta(item.targetCleanupState).label }}
          </VTag>
        </div>

        <div class="sm-compare">
          <div class="sm-compare-cell">
            <span class="sm-compare-label">
              旧附件
              <template v-if="item.sourceSnapshot?.mediaType">
                · {{ item.sourceSnapshot.mediaType }}
              </template>
              <template v-if="item.sourceSnapshot?.size !== undefined">
                · {{ formatBytes(item.sourceSnapshot.size) }}
              </template>
            </span>
            <a
              v-if="oldPermalink(item)"
              :href="oldPermalink(item)"
              class="sm-compare-value"
              :title="item.sourceSnapshot?.permalink"
              target="_blank"
              rel="noopener noreferrer"
            >
              {{ item.sourceSnapshot?.permalink }}
            </a>
            <span
              v-else
              class="sm-compare-value sm-mono"
              :title="item.sourceSnapshot?.permalink || undefined"
            >
              {{ item.sourceSnapshot?.permalink || "—" }}
            </span>
          </div>
          <div class="sm-compare-cell">
            <span class="sm-compare-label">
              新附件
              <template v-if="item.newAttachmentName">
                · <span class="sm-mono">{{ item.newAttachmentName }}</span>
              </template>
            </span>
            <template v-if="item.newAttachmentName">
              <a
                v-if="newPermalink(item)"
                :href="newPermalink(item)"
                class="sm-compare-value"
                :title="item.newPermalink"
                target="_blank"
                rel="noopener noreferrer"
              >
                {{ item.newPermalink }}
              </a>
              <span
                v-else-if="item.newPermalink"
                class="sm-compare-value sm-mono"
                :title="item.newPermalink"
              >
                {{ item.newPermalink }}
              </span>
              <span v-else class="sm-compare-value text-foreground-muted">—</span>
            </template>
            <span v-else class="sm-compare-value text-foreground-muted">尚未生成新附件</span>
          </div>
        </div>

        <div v-if="showItemProgress(item)" class="flex flex-col gap-1" data-testid="item-progress">
          <div class="flex flex-wrap items-center justify-between gap-2 text-xs text-foreground-secondary">
            <span>
              已传 {{ formatBytes(itemTransferredBytes(item)) }}
              <template v-if="itemTotalBytes(item) !== undefined">
                / {{ formatBytes(itemTotalBytes(item)) }}
              </template>
              （{{ formatPercent(itemProgressPercent(item)) }}）
            </span>
            <span v-if="activeItem(item.name)">
              当前速度 {{ formatSpeed(itemSpeed(item)) }}
            </span>
          </div>
          <div class="sm-progress-track sm-progress-mini">
            <div
              class="sm-progress-fill"
              :class="job.phase === 'PAUSED' ? 'sm-progress-fill--warning' : ''"
              :style="{ width: `${itemProgressPercent(item)}%` }"
            ></div>
          </div>
        </div>

        <div
          v-if="
            item.oldAttachmentCleanupError ||
            item.targetCleanupError ||
            item.verifyError ||
            item.error
          "
          class="flex flex-col gap-1"
          data-testid="item-errors"
        >
          <p v-if="item.error" class="sm-detail-error">
            转存失败<template v-if="item.error.code">（{{ item.error.code }}）</template>：
            {{ item.error.message || "未知原因" }}
          </p>
          <p v-if="item.verifyError" class="sm-detail-error">
            新链接校验不可验证：{{ item.verifyError }}
          </p>
          <p v-if="item.oldAttachmentCleanupError" class="sm-detail-error">
            旧附件清理失败原因：{{ item.oldAttachmentCleanupError }}
          </p>
          <p v-if="item.targetCleanupError" class="sm-detail-error">
            新附件清理失败原因：{{ item.targetCleanupError }}
          </p>
        </div>

        <div
          v-if="item.forceFinalizedBy || item.forceFinalizeTarget"
          class="sm-notice sm-notice--warning"
          data-testid="item-force-finalized"
        >
          <span class="sm-notice-dot" aria-hidden="true"></span>
          <span>
            已由 {{ item.forceFinalizedBy || "管理员" }} 于
            {{ formatDateTime(item.forceFinalizedAt) }} 执行强制兜底清理（目标：
            {{
              item.forceFinalizeTarget === "OLD_ATTACHMENT"
                ? "旧附件"
                : item.forceFinalizeTarget === "NEW_ATTACHMENT"
                  ? "新附件"
                  : "—"
            }}），存储对象可能残留。
            <template v-if="item.forceFinalizeReason">原因：{{ item.forceFinalizeReason }}</template>
          </span>
        </div>

        <div v-if="item.abandonedBy || item.abandonedAt" class="sm-detail-meta">
          <span>已放弃：{{ item.abandonedBy || "—" }}</span>
          <span v-if="item.abandonedAt">{{ formatDateTime(item.abandonedAt) }}</span>
        </div>

        <div
          v-if="showRetry(item) || showAbandon(item) || showForceFinalize(item)"
          class="sm-detail-actions"
        >
          <VButton
            v-if="showRetry(item)"
            size="sm"
            variant="outline"
            :disabled="retryDisabled(item)"
            :loading="isActionLoading('item-retry', item)"
            :title="job.phase === 'PAUSED' ? '任务已暂停，请先继续任务后再重试失败项' : undefined"
            :data-testid="`item-retry-${item.name}`"
            @click="emit('retry', item)"
          >
            重试
          </VButton>
          <span
            v-if="showRetry(item) && job.phase === 'PAUSED'"
            class="text-xs text-foreground-muted"
          >
            已暂停，请先继续任务后再重试
          </span>
          <VButton
            v-if="showAbandon(item)"
            size="sm"
            color="danger"
            variant="soft"
            :disabled="!!actionLoading"
            :loading="isActionLoading('item-abandon', item)"
            :data-testid="`item-abandon-${item.name}`"
            @click="emit('abandon', item)"
          >
            放弃转存该文件
          </VButton>
          <VButton
            v-if="showForceFinalize(item)"
            size="sm"
            color="danger"
            variant="outline"
            :disabled="!!actionLoading"
            :data-testid="`item-force-finalize-${item.name}`"
            @click="emit('force-finalize', item)"
          >
            强制兜底清理
          </VButton>
        </div>
      </li>
    </ul>

    <div
      v-if="total > 0"
      class="flex justify-end border-t border-border pt-3"
      data-testid="items-pagination"
    >
      <VPagination
        :page="page"
        :size="size"
        :total="total"
        :size-options="DEFAULT_PAGE_SIZE_OPTIONS"
        @change="emit('page-change', $event)"
      />
    </div>
    </div>
  </section>
</template>
