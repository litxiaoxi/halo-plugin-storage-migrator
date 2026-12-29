<script setup lang="ts">
import {
  VButton,
  VCard,
  VEntity,
  VEntityContainer,
  VPageHeader,
  VPageShell,
  VPagination,
  VTag,
} from "@halo-dev/components";
import { computed, onMounted, ref } from "vue";
import { useRouter } from "vue-router";
import RiAddLine from "~icons/ri/add-line";
import RiFolderTransferLine from "~icons/ri/folder-transfer-line";
import RiRefreshLine from "~icons/ri/refresh-line";
import { storageMigratorApi } from "@/api/client";
import {
  MigrationApiError,
  normalizeApiError,
  notifyApiError,
  notifySuccess,
} from "@/api/errors";
import type { ActiveJobResponse, JobSummary } from "@/api/types";
import EmptyState from "@/components/common/EmptyState.vue";
import ErrorState from "@/components/common/ErrorState.vue";
import LoadingState from "@/components/common/LoadingState.vue";
import PhaseTag from "@/components/common/PhaseTag.vue";
import ReasonConfirmModal from "@/components/common/ReasonConfirmModal.vue";
import { formatBytes, formatDateTime } from "@/utils/format";
import { isTerminalPhase, phaseMeta } from "@/utils/phase";

const router = useRouter();

const jobs = ref<JobSummary[]>([]);
const total = ref(0);
const page = ref(1);
const size = ref(10);
const loading = ref(false);
const loaded = ref(false);
const refreshing = ref(false);
const jobsError = ref<MigrationApiError | null>(null);

const activeJob = ref<ActiveJobResponse>({ active: false });
const activeError = ref<MigrationApiError | null>(null);

const forceAbortVisible = ref(false);
const forceAbortTarget = ref<JobSummary | null>(null);
const forceAbortLoading = ref(false);
const forceAbortError = ref<string | null>(null);

const rescanVisible = ref(false);
const rescanTarget = ref<JobSummary | null>(null);
const rescanLoading = ref(false);
const rescanError = ref<string | null>(null);

const retryingJobName = ref<string | null>(null);

const hasActiveLock = computed(() => activeJob.value.active);

const activeJobName = computed(
  () => activeJob.value.job?.name || activeJob.value.lock?.activeJobName || undefined
);

const lockDisableReason =
  "当前有活动任务或清理重试占用全局锁，结束前不能新建迁移任务，终态清理入口暂不可用";

const lockDescription = computed(() => {
  if (!activeJob.value.active) return "";
  const lock = activeJob.value.lock;
  const job = activeJob.value.job;
  const name = activeJobName.value;
  if (lock?.purpose === "CLEANUP_RETRY") {
    return name
      ? `正在对任务 ${name} 执行终态清理重试（临时持有全局锁），清理结束前不能新建迁移任务。`
      : "正在执行终态清理重试（临时持有全局锁），清理结束前不能新建迁移任务。";
  }
  if (job) {
    return `活动任务 ${job.name} 当前处于「${phaseMeta(job.phase).label}」，任务结束前不能新建迁移任务。`;
  }
  if (name) {
    return `活动任务 ${name} 正在执行中，任务结束前不能新建迁移任务。`;
  }
  const createdBy = lock?.createdBy ? `由 ${lock.createdBy} ` : "";
  return `全局锁${createdBy}持有中，任务结束前不能新建迁移任务。`;
});

/** Active job is pinned to the top of the first page even when it lives on another page. */
const displayJobs = computed<JobSummary[]>(() => {
  const list = [...jobs.value];
  const activeSummary = activeJob.value.active ? activeJob.value.job : undefined;
  if (!activeSummary) {
    return list;
  }
  const index = list.findIndex((job) => job.name === activeSummary.name);
  if (index === -1) {
    return [activeSummary, ...list];
  }
  return [list[index]!, ...list.slice(0, index), ...list.slice(index + 1)];
});

function isActiveJob(job: JobSummary): boolean {
  if (!activeJob.value.active) return false;
  if (activeJob.value.job?.name === job.name) return true;
  return !activeJob.value.job && activeJob.value.lock?.activeJobName === job.name;
}

async function fetchJobs() {
  try {
    const result = await storageMigratorApi.listJobs({
      page: page.value,
      size: size.value,
    });
    jobs.value = result.items ?? [];
    total.value = result.total ?? 0;
    jobsError.value = null;
    loaded.value = true;
  } catch (error) {
    jobsError.value = normalizeApiError(error, "任务列表加载失败");
  }
}

async function fetchActive() {
  try {
    activeJob.value = await storageMigratorApi.activeJob();
    activeError.value = null;
  } catch (error) {
    activeError.value = normalizeApiError(error, "活动任务状态加载失败");
  }
}

async function refresh() {
  refreshing.value = true;
  if (!loaded.value) {
    loading.value = true;
  }
  try {
    await Promise.all([fetchJobs(), fetchActive()]);
  } finally {
    loading.value = false;
    refreshing.value = false;
  }
}

onMounted(() => {
  void refresh();
});

function handlePageChange(value: { page: number; size: number }) {
  page.value = value.page;
  size.value = value.size;
  void fetchJobs();
}

function goCreate() {
  if (hasActiveLock.value) return;
  void router.push({ name: "StorageMigratorNew" });
}

function openJob(name: string) {
  if (!name) return;
  void router.push({ name: "StorageMigratorJobDetail", params: { name } });
}

function openForceAbort(job: JobSummary) {
  forceAbortTarget.value = job;
  forceAbortError.value = null;
  forceAbortVisible.value = true;
}

async function submitForceAbort(payload: { reason: string }) {
  const target = forceAbortTarget.value;
  if (!target) return;
  forceAbortLoading.value = true;
  forceAbortError.value = null;
  try {
    await storageMigratorApi.forceAbortJob(target.name, {
      confirm: true,
      reason: payload.reason,
    });
    // Lock records are removed asynchronously by Halo GC; poll briefly so the
    // list does not stay stuck on a stale lock pointing to an aborted job.
    if (activeJob.value.active) {
      for (let attempt = 0; attempt < 8; attempt += 1) {
        await new Promise((resolve) => setTimeout(resolve, 300));
        await fetchActive();
        if (!activeJob.value.active) break;
        if (activeJob.value.lock?.purpose === "CLEANUP_RETRY") break;
        const lockJob = activeJob.value.job;
        if (lockJob && !isTerminalPhase(lockJob.phase)) break;
      }
    }
    forceAbortVisible.value = false;
    forceAbortTarget.value = null;
    notifySuccess(`已强制终止任务 ${target.name}`);
    await refresh();
  } catch (error) {
    const normalized = notifyApiError(error, "强制终止任务失败");
    forceAbortError.value = normalized.message;
  } finally {
    forceAbortLoading.value = false;
  }
}

async function runCleanupRetry(job: JobSummary) {
  if (hasActiveLock.value || retryingJobName.value) return;
  retryingJobName.value = job.name;
  try {
    await storageMigratorApi.cleanupRetry(job.name, {});
    notifySuccess("已开始重试清理，请稍后刷新查看结果");
    await refresh();
  } catch (error) {
    notifyApiError(error, "重试清理失败");
    await refresh();
  } finally {
    retryingJobName.value = null;
  }
}

function openRescan(job: JobSummary) {
  if (hasActiveLock.value) return;
  rescanTarget.value = job;
  rescanError.value = null;
  rescanVisible.value = true;
}

async function submitRescan(payload: { reason: string }) {
  const target = rescanTarget.value;
  if (!target) return;
  rescanLoading.value = true;
  rescanError.value = null;
  try {
    await storageMigratorApi.cleanupRetry(target.name, {
      includeRetainedReferenced: true,
      confirm: true,
      reason: payload.reason,
    });
    rescanVisible.value = false;
    rescanTarget.value = null;
    notifySuccess("已提交重新扫描并清理");
    await refresh();
  } catch (error) {
    const normalized = notifyApiError(error, "重新扫描并清理失败");
    rescanError.value = normalized.message;
  } finally {
    rescanLoading.value = false;
  }
}

function dispositionChips(job: JobSummary): string[] {
  const chips: string[] = [];
  if (job.oldAttachmentDisposition === "KEEP_OLD") chips.push("旧附件：保留");
  if (job.oldAttachmentDisposition === "DELETE_OLD") chips.push("旧附件：删除");
  if (job.newAttachmentDisposition === "KEEP_NEW") chips.push("已转存附件：保留");
  if (job.newAttachmentDisposition === "DELETE_NEW") chips.push("已转存附件：删除");
  return chips;
}

function canShowCleanupRetry(job: JobSummary): boolean {
  return isTerminalPhase(job.phase) && job.hasPendingCleanup;
}

function showRowProgress(job: JobSummary): boolean {
  return !isTerminalPhase(job.phase) && (job.totalBytes ?? 0) > 0;
}

function rowProgressPercent(job: JobSummary): number {
  const total = job.totalBytes ?? 0;
  if (total <= 0) return 0;
  return Math.max(0, Math.min(100, ((job.transferredBytes ?? 0) / total) * 100));
}

function canShowRescan(job: JobSummary): boolean {
  return job.hasRetainedReferenced;
}

function showForceAbort(job: JobSummary): boolean {
  return !isTerminalPhase(job.phase);
}

const forceAbortDescription = computed(() => {
  const target = forceAbortTarget.value;
  if (!target) return "";
  return `即将强制终止任务 ${target.name}（当前阶段：${phaseMeta(target.phase).label}）。`;
});

const rescanDescription = computed(() => {
  const target = rescanTarget.value;
  if (!target) return "";
  return `任务 ${target.name} 存在因仍被引用而保留的附件。此操作将重新扫描全部公开 API 可读的非排除扩展记录，仅在确认零引用后才删除对应附件，并记录操作者、时间与原因。`;
});
</script>

<template>
  <VPageShell>
    <template #header>
      <VPageHeader
        title="存储策略迁移"
        subtitle="将附件转存到其他存储策略，并按需原位改写站点内全部扩展记录中的旧链接引用"
      >
        <template #icon>
          <RiFolderTransferLine />
        </template>
        <template #actions>
          <div class="flex flex-wrap items-center gap-2">
            <VButton
              size="sm"
              variant="outline"
              :loading="refreshing"
              data-testid="refresh-jobs"
              @click="refresh"
            >
              <template #icon>
                <RiRefreshLine />
              </template>
              刷新
            </VButton>
            <span :title="hasActiveLock ? lockDisableReason : undefined">
              <VButton
                color="primary"
                size="sm"
                :disabled="hasActiveLock"
                data-testid="create-job-button"
                @click="goCreate"
              >
                <template #icon>
                  <RiAddLine />
                </template>
                新建迁移任务
              </VButton>
            </span>
          </div>
        </template>
      </VPageHeader>
    </template>

    <div class="sm-page py-4">
      <div class="sm-content">
        <div
          v-if="hasActiveLock"
          class="sm-notice sm-notice--warning"
          role="status"
          data-testid="active-lock-banner"
        >
          <span class="sm-notice-dot" aria-hidden="true"></span>
          <div class="flex min-w-0 flex-1 flex-col gap-1">
            <span class="font-medium text-foreground">
              当前存在未收尾任务或清理重试占用全局锁
            </span>
            <span>{{ lockDescription }}</span>
            <span>
              全局锁释放前不能新建迁移任务；终态任务的「重试清理 / 重新扫描并清理」入口暂不可用。
            </span>
          </div>
          <VButton
            v-if="activeJobName"
            size="sm"
            variant="outline"
            data-testid="open-active-job"
            @click="openJob(activeJobName)"
          >
            前往活动任务
          </VButton>
        </div>

        <div v-if="activeError" class="sm-notice sm-notice--danger" role="alert">
          <span class="sm-notice-dot" aria-hidden="true"></span>
          <div class="flex min-w-0 flex-1 flex-col gap-1">
            <span class="font-medium text-foreground">活动任务状态加载失败</span>
            <span>{{ activeError.message }}，当前锁状态可能不准确。</span>
          </div>
          <VButton size="sm" variant="outline" @click="refresh">重试</VButton>
        </div>

        <VCard flush>
          <LoadingState v-if="loading && !loaded" label="正在加载迁移任务…" />

          <ErrorState
            v-else-if="jobsError && !loaded"
            title="任务列表加载失败"
            :message="jobsError.message"
            @retry="refresh"
          />

          <template v-else>
            <div
              v-if="jobsError"
              class="sm-notice sm-notice--danger m-4"
              role="alert"
            >
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <div class="flex min-w-0 flex-1 flex-col gap-1">
                <span class="font-medium text-foreground">刷新任务列表失败</span>
                <span>{{ jobsError.message }}</span>
              </div>
              <VButton size="sm" variant="outline" @click="refresh">重试</VButton>
            </div>

            <EmptyState
              v-if="displayJobs.length === 0"
              title="暂无迁移任务"
              message="点击右上角「新建迁移任务」，选择源策略与附件，完成兼容性与影响面预检后提交。"
            >
              <VButton color="primary" size="sm" :disabled="hasActiveLock" @click="goCreate">
                新建迁移任务
              </VButton>
            </EmptyState>

            <VEntityContainer v-else class="sm-job-list">
              <VEntity
                v-for="job in displayJobs"
                :key="job.name"
                :is-selected="isActiveJob(job)"
                :class="['sm-job-row', isActiveJob(job) ? 'sm-job-row--active' : '']"
                :data-job-name="job.name"
                data-testid="job-row"
              >
                <template #start>
                  <div class="flex min-w-0 flex-1 flex-col gap-2">
                    <div class="flex flex-wrap items-center gap-2">
                      <span class="sm-mono font-medium text-foreground">{{ job.name }}</span>
                      <PhaseTag :phase="job.phase" />
                      <VTag
                        v-if="isActiveJob(job)"
                        color="primary"
                        variant="soft"
                        size="sm"
                        dot
                        data-testid="active-job-tag"
                      >
                        活动任务
                      </VTag>
                      <span
                        v-if="phaseMeta(job.phase).marker"
                        class="text-xs text-foreground-secondary"
                      >
                        {{ phaseMeta(job.phase).marker?.description }}
                      </span>
                    </div>

                    <div class="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-foreground-secondary">
                      <span class="sm-policy-flow">
                        <span class="sm-policy-name" :title="job.sourcePolicyName || undefined">
                          {{ job.sourcePolicyName || "—" }}
                        </span>
                        <span class="sm-policy-arrow" aria-hidden="true">→</span>
                        <span class="sm-policy-name" :title="job.targetPolicyName || undefined">
                          {{ job.targetPolicyName || "—" }}
                        </span>
                      </span>
                      <span>创建于 {{ formatDateTime(job.creationTimestamp) }}</span>
                      <span v-if="job.createdBy">操作者 {{ job.createdBy }}</span>
                      <span v-if="job.finishedAt">结束于 {{ formatDateTime(job.finishedAt) }}</span>
                    </div>

                    <div class="sm-chip-row">
                      <span class="sm-chip">附件 {{ job.attachmentCount }}</span>
                      <span
                        class="sm-chip"
                        :class="job.transferredCount > 0 ? 'sm-chip--success' : ''"
                      >
                        成功 {{ job.transferredCount }}
                      </span>
                      <span
                        v-if="job.failedCount > 0"
                        class="sm-chip sm-chip--danger"
                      >
                        失败 {{ job.failedCount }}
                      </span>
                      <span v-if="job.abandonedCount > 0" class="sm-chip">
                        已放弃 {{ job.abandonedCount }}
                      </span>
                      <span
                        v-if="job.totalBytes !== null && job.totalBytes !== undefined"
                        class="sm-chip"
                      >
                        已传 {{ formatBytes(job.transferredBytes) }} /
                        {{ formatBytes(job.totalBytes) }}
                      </span>
                      <span v-else-if="(job.transferredBytes || 0) > 0" class="sm-chip">
                        已传 {{ formatBytes(job.transferredBytes) }}
                      </span>
                      <span class="sm-chip">
                        {{
                          job.rewriteReferences === true
                            ? `改写开启（改写项 ${job.rewriteItemCount}，成功 ${job.rewrittenCount}${
                                job.failedRewriteItemCount > 0
                                  ? `，失败 ${job.failedRewriteItemCount}`
                                  : ""
                              }）`
                            : job.rewriteReferences === false
                              ? "不改写链接引用"
                              : "待选择是否改写"
                        }}
                      </span>
                      <span v-for="chip in dispositionChips(job)" :key="chip" class="sm-chip">
                        {{ chip }}
                      </span>
                    </div>

                    <div
                      v-if="showRowProgress(job)"
                      class="sm-job-progress"
                      data-testid="job-row-progress"
                    >
                      <div class="sm-progress-track sm-progress-mini">
                        <div
                          class="sm-progress-fill"
                          :class="job.phase === 'PAUSED' ? 'sm-progress-fill--warning' : ''"
                          :style="{ width: `${rowProgressPercent(job)}%` }"
                        ></div>
                      </div>
                    </div>
                  </div>
                </template>

                <template #end>
                  <div class="flex flex-wrap items-center justify-end gap-2">
                    <VButton
                      size="sm"
                      variant="outline"
                      :data-testid="`open-job-${job.name}`"
                      @click="openJob(job.name)"
                    >
                      查看详情
                    </VButton>

                    <VButton
                      v-if="canShowCleanupRetry(job)"
                      size="sm"
                      variant="outline"
                      :disabled="hasActiveLock || retryingJobName === job.name"
                      :loading="retryingJobName === job.name"
                      :title="
                        hasActiveLock
                          ? '当前有活动任务或清理重试占用全局锁，暂不能重试清理'
                          : '重试清理该任务遗留的待清理项'
                      "
                      :data-testid="`cleanup-retry-${job.name}`"
                      @click="runCleanupRetry(job)"
                    >
                      重试清理
                    </VButton>

                    <VButton
                      v-if="canShowRescan(job)"
                      size="sm"
                      variant="outline"
                      :disabled="hasActiveLock"
                      :title="
                        hasActiveLock
                          ? '当前有活动任务或清理重试占用全局锁，暂不能重新扫描并清理'
                          : '重新扫描全部非排除记录后清理因被引用保留的附件（需管理员确认并填写原因）'
                      "
                      :data-testid="`cleanup-rescan-${job.name}`"
                      @click="openRescan(job)"
                    >
                      重新扫描并清理
                    </VButton>

                    <VButton
                      v-if="showForceAbort(job)"
                      size="sm"
                      color="danger"
                      variant="soft"
                      :data-testid="`force-abort-${job.name}`"
                      @click="openForceAbort(job)"
                    >
                      强制终止
                    </VButton>
                  </div>
                </template>
              </VEntity>
            </VEntityContainer>

            <div
              v-if="displayJobs.length > 0"
              class="flex justify-end border-t border-border p-3"
            >
              <VPagination
                :page="page"
                :size="size"
                :total="total"
                @change="handlePageChange"
              />
            </div>
          </template>
        </VCard>
      </div>
    </div>

    <ReasonConfirmModal
      :visible="forceAbortVisible"
      title="强制终止迁移任务"
      :description="forceAbortDescription"
      confirm-label="强制终止任务"
      checkbox-label="我确认强制终止该任务，并已告知相关管理员"
      reason-label="终止原因"
      reason-placeholder="请填写强制终止的原因（必填，将记录在任务审计信息中）"
      risk-text="强制终止会立即停止调度并尽量取消在途上传/清理，任务将被标记为「已强制终止（ABORTED）」。该操作不会改写任何扩展记录，也不会删除任何附件；停留在清理中的清理项会回到待清理状态，可在任务结束后使用「重试清理」继续处理。"
      :loading="forceAbortLoading"
      :error="forceAbortError"
      @update:visible="(value) => (forceAbortVisible = value)"
      @confirm="submitForceAbort"
    />

    <ReasonConfirmModal
      :visible="rescanVisible"
      title="重新扫描并清理"
      :description="rescanDescription"
      confirm-label="重新扫描并清理"
      checkbox-label="我确认重新扫描全部非排除记录，并了解清理操作不可恢复"
      reason-label="操作原因"
      reason-placeholder="请填写重新扫描并清理的原因（必填，将记录在审计信息中）"
      risk-text="该操作会重新扫描全部公开 API 可读的非排除扩展记录，仅在确认零引用后才删除对应旧/新附件；仍被引用的附件会继续保持保留状态。未注册孤儿扩展、磁盘主题模板文件、外站嵌入与外部搜索索引不在扫描范围内。"
      :loading="rescanLoading"
      :error="rescanError"
      @update:visible="(value) => (rescanVisible = value)"
      @confirm="submitRescan"
    />
  </VPageShell>
</template>
