<script setup lang="ts">
import {
  VButton,
  VCard,
  VPageHeader,
  VPageShell,
  VTag,
  VPagination,
} from "@halo-dev/components";
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import RiArrowLeftLine from "~icons/ri/arrow-left-line";
import RiArrowRightSLine from "~icons/ri/arrow-right-s-line";
import RiFileList3Line from "~icons/ri/file-list-3-line";
import RiRefreshLine from "~icons/ri/refresh-line";
import { storageMigratorApi } from "@/api/client";
import {
  ERROR_CODES,
  normalizeApiError,
  notifyApiError,
  notifySuccess,
  notifyWarning,
  type MigrationApiError,
} from "@/api/errors";
import type {
  ActiveJobResponse,
  ConflictAction,
  ForceFinalizeTarget,
  HealthCheckProgress,
  HealthCheckResult,
  ItemDetail,
  JobDetail,
  NewAttachmentDisposition,
  OldAttachmentDisposition,
  ProgressSnapshot,
  RewriteItemDetail,
  RollbackWarningsResult,
} from "@/api/types";
import CancelJobModal from "@/components/detail/CancelJobModal.vue";
import ConfirmJobModal from "@/components/detail/ConfirmJobModal.vue";
import ForceFinalizeModal from "@/components/detail/ForceFinalizeModal.vue";
import JobItemsPanel from "@/components/detail/JobItemsPanel.vue";
import JobPhaseStepper from "@/components/detail/JobPhaseStepper.vue";
import JobProgressPanel from "@/components/detail/JobProgressPanel.vue";
import JobRewritePanel from "@/components/detail/JobRewritePanel.vue";
import JobStatusHero from "@/components/detail/JobStatusHero.vue";
import RewriteDecisionPanel from "@/components/detail/RewriteDecisionPanel.vue";
import RollbackChoicePanel from "@/components/detail/RollbackChoicePanel.vue";
import RollbackJobModal from "@/components/detail/RollbackJobModal.vue";
import ErrorState from "@/components/common/ErrorState.vue";
import LoadingState from "@/components/common/LoadingState.vue";
import NetworkSpeedIndicator from "@/components/common/NetworkSpeedIndicator.vue";
import PhaseTag from "@/components/common/PhaseTag.vue";
import ReasonConfirmModal from "@/components/common/ReasonConfirmModal.vue";
import { useJobList } from "@/composables/useJobList";
import {
  actionKey,
  hasRollbackConflict,
  isCancelAllowed,
  isForceAbortAllowed,
  isRollbackAllowed,
  isTransferPhase,
  lockPurposeLabel,
  oldCleanupMeta,
  oldCleanupSummary,
  rewriteDecisionLabel,
  shouldPollDetail,
  shouldPollProgress,
  showCleanupCard as showCleanupCardFor,
  targetCleanupMeta,
  transferredCleanupSummary,
} from "@/utils/detail";
import { formatBytes, formatDateTime } from "@/utils/format";
import type { StatusActionKind } from "@/utils/jobStatus";
import { useClientPagination } from "@/utils/pagination";
import { isTerminalPhase, phaseMeta } from "@/utils/phase";

const route = useRoute();
const router = useRouter();

const jobName = computed(() => {
  const raw = route.params.name;
  return Array.isArray(raw) ? raw[0] || "" : raw || "";
});

const job = ref<JobDetail | null>(null);
const progress = ref<ProgressSnapshot | null>(null);
const activeJob = ref<ActiveJobResponse>({ active: false });
const loading = ref(false);
const loaded = ref(false);
const error = ref<MigrationApiError | null>(null);
const refreshError = ref<MigrationApiError | null>(null);
const refreshing = ref(false);
const actionLoading = ref<string | null>(null);

// ------------------------------------------------------------------ modals
const cancelVisible = ref(false);
const cancelLoading = ref(false);
const cancelError = ref<string | null>(null);

const abandonVisible = ref(false);
const abandonTarget = ref<ItemDetail | null>(null);
const abandonScope = ref<"item" | "all">("item");
const abandonLoading = ref(false);
const abandonError = ref<string | null>(null);

const confirmVisible = ref(false);
const confirmChecking = ref(false);
const confirmConfirming = ref(false);
const confirmResult = ref<HealthCheckResult | null>(null);
const confirmProgress = ref<HealthCheckProgress | null>(null);
const confirmError = ref<string | null>(null);

const rollbackVisible = ref(false);
const rollbackChecking = ref(false);
const rollbackSubmitting = ref(false);
const rollbackWarnings = ref<RollbackWarningsResult | null>(null);
const rollbackError = ref<string | null>(null);

const rollbackChoiceLoading = ref(false);
const rollbackChoiceError = ref<string | null>(null);

const rewriteDecisionLoading = ref(false);
const rewriteDecisionError = ref<string | null>(null);

const rescanVisible = ref(false);
const rescanLoading = ref(false);
const rescanError = ref<string | null>(null);

const forceFinalizeVisible = ref(false);
const forceFinalizeItemTarget = ref<ItemDetail | null>(null);
const forceFinalizeLoading = ref(false);
const forceFinalizeError = ref<string | null>(null);

const forceAbortVisible = ref(false);
const forceAbortLoading = ref(false);
const forceAbortError = ref<string | null>(null);

// ------------------------------------------------------- paginated lists
const rewriteStateFilter = ref("");

const {
  data: itemsData,
  page: itemsPage,
  size: itemsSize,
  loading: itemsLoading,
  error: itemsError,
  fetch: fetchItems,
  changePage: handleItemsPageChange,
  reset: resetItemsList,
} = useJobList<ItemDetail>({
  jobName,
  loader: (name, page, size) => storageMigratorApi.listJobItems(name, { page, size }),
  errorMessage: "附件项加载失败",
});

const {
  data: rewriteData,
  page: rewritePage,
  size: rewriteSize,
  loading: rewriteLoading,
  error: rewriteError,
  fetch: fetchRewriteItems,
  changePage: handleRewritePageChange,
  reset: resetRewriteList,
  clear: clearRewrite,
} = useJobList<RewriteItemDetail>({
  jobName,
  loader: (name, page, size) =>
    storageMigratorApi.listJobRewriteItems(name, {
      page,
      size,
      state: rewriteStateFilter.value || undefined,
    }),
  errorMessage: "改写项加载失败",
});

const {
  data: rollbackItemsData,
  page: rollbackItemsPage,
  size: rollbackItemsSize,
  loading: rollbackItemsLoading,
  error: rollbackItemsError,
  fetch: fetchRollbackItems,
  changePage: handleRollbackItemsPageChange,
  reset: resetRollbackItemsList,
  clear: clearRollbackItems,
} = useJobList<ItemDetail>({
  jobName,
  loader: (name, page, size) =>
    storageMigratorApi.listJobItems(name, { page, size, state: "TRANSFERRED" }),
  errorMessage: "已转存附件加载失败",
});

function shouldLoadRewrite(job: JobDetail): boolean {
  return (
    !!job.rewriteReferences ||
    job.rewriteItemCount > 0 ||
    rewriteStateFilter.value !== ""
  );
}

async function refreshLists() {
  const current = job.value;
  if (!current) return;
  const tasks: Promise<void>[] = [fetchItems()];
  if (shouldLoadRewrite(current)) {
    tasks.push(fetchRewriteItems());
  } else {
    clearRewrite();
  }
  if (current.phase === "ROLLBACK_AWAITING_CHOICE") {
    tasks.push(fetchRollbackItems());
  } else {
    clearRollbackItems();
  }
  await Promise.all(tasks);
}

function resetLists() {
  resetItemsList();
  resetRewriteList();
  rewriteStateFilter.value = "";
  resetRollbackItemsList();
}

function handleRewriteStateFilter(value: string) {
  if (rewriteStateFilter.value === value) return;
  rewriteStateFilter.value = value;
  rewritePage.value = 1;
  void fetchRewriteItems();
}

function showConflictsInRewritePanel() {
  rewriteStateFilter.value = "ROLLBACK_CONFLICT";
  rewritePage.value = 1;
  void fetchRewriteItems();
}

// --------------------------------------------------------------- computed
const items = computed(() => itemsData.value?.items ?? []);
const itemsTotal = computed(() => itemsData.value?.total ?? 0);
const rewriteItems = computed(() => rewriteData.value?.items ?? []);
const rewriteTotal = computed(() => rewriteData.value?.total ?? 0);
const excludedRewriteCount = computed(() => job.value?.excludedRewriteCount ?? 0);
const rollbackItems = computed(() => rollbackItemsData.value?.items ?? []);
const rollbackItemsTotal = computed(() => rollbackItemsData.value?.total ?? 0);
const failedCount = computed(() => job.value?.failedCount ?? 0);
const showProgress = computed(() => !!job.value && isTransferPhase(job.value.phase));
const canPause = computed(() => job.value?.phase === "RUNNING" && !job.value.pauseRequested);
const canResume = computed(() => job.value?.phase === "PAUSED");
const canCancel = computed(() => !!job.value && isCancelAllowed(job.value.phase));
const canRollback = computed(() => !!job.value && isRollbackAllowed(job.value.phase));
const canForceAbort = computed(() => !!job.value && isForceAbortAllowed(job.value.phase));
const canConfirm = computed(() => job.value?.phase === "AWAITING_CONFIRM");
const hasConflicts = computed(() => hasRollbackConflict(job.value));
const conflictCount = computed(() => job.value?.rollbackConflictCount ?? 0);
const showRewritePanel = computed(
  () =>
    !!job.value &&
    (job.value.rewriteReferences ||
      job.value.rewriteItemCount > 0 ||
      rewriteItems.value.length > 0 ||
      rewriteTotal.value > 0 ||
      rewriteStateFilter.value !== "" ||
      !!rewriteError.value)
);
const showCleanupActions = computed(() => showCleanupCardFor(job.value));
const cleanupRetryActive = computed(() => job.value?.activeLock?.purpose === "CLEANUP_RETRY");
const lockBlocksCleanup = computed(() => activeJob.value.active || cleanupRetryActive.value);

// Detail panels default to expanded only while they hold the current work;
// auxiliary lists collapse so the status hero and action card stay dominant.
type PanelKind = "items" | "rewrite";
const panelOverrides = reactive<Partial<Record<PanelKind, boolean>>>({});

function defaultItemsOpen(current: JobDetail): boolean {
  return (
    current.phase === "RUNNING" ||
    current.phase === "PAUSED" ||
    current.phase === "PARTIALLY_FAILED" ||
    current.phase === "CANCELLING" ||
    current.phase === "CANCEL_CLEANING" ||
    current.phase === "CLEANING" ||
    current.phase === "ROLLBACK_CLEANING" ||
    isTerminalPhase(current.phase)
  );
}

function defaultRewriteOpen(current: JobDetail): boolean {
  return (
    current.phase === "REWRITING" ||
    current.phase === "ROLLBACK_AWAITING_CONFLICT" ||
    hasRollbackConflict(current)
  );
}

const itemsOpen = computed(() =>
  job.value
    ? (panelOverrides.items ?? (defaultItemsOpen(job.value) || !!itemsError.value))
    : false
);
const rewriteOpen = computed(() =>
  job.value
    ? (panelOverrides.rewrite ?? (defaultRewriteOpen(job.value) || !!rewriteError.value))
    : false
);

const phaseSubtitle = computed(() => {
  if (!job.value) return "查看任务阶段、转存进度、附件项与改写结果，并执行确认、回滚、取消与清理操作";
  return (
    phaseMeta(job.value.phase).marker?.description ||
    "查看任务阶段、转存进度、附件项与改写结果，并执行确认、回滚、取消与清理操作"
  );
});

const waitingNotice = computed(() => {
  if (!job.value) return false;
  return !!job.value.activeLock && !isTerminalPhase(job.value.phase);
});

const cleanupLockReason = computed(() => {
  if (cleanupRetryActive.value) {
    return "正在对该任务执行终态清理重试，请等待完成…";
  }
  if (activeJob.value.active) {
    const lock = activeJob.value.lock;
    const name = activeJob.value.job?.name || lock?.activeJobName || "";
    const purpose = lock ? lockPurposeLabel(lock.purpose) : "任务";
    return name
      ? `当前有${purpose}（${name}）占用全局锁，结束前不能重试清理。`
      : `当前有${purpose}占用全局锁，结束前不能重试清理。`;
  }
  return "";
});

const oldSummaryLine = computed(() => {
  const summary = oldCleanupSummary(job.value);
  const parts = Object.entries(summary).map(
    ([state, count]) => `${oldCleanupMeta(state).label} ${count}`
  );
  return parts.length > 0 ? parts.join("、") : "无需清理";
});

const targetSummaryLine = computed(() => {
  const summary = transferredCleanupSummary(job.value);
  const parts = Object.entries(summary).map(
    ([state, count]) => `${targetCleanupMeta(state).label} ${count}`
  );
  return parts.length > 0 ? parts.join("、") : "无需清理";
});

const cancelOutcomeText = computed(() => {
  if (!job.value) return "";
  const transferred = job.value.transferredCount || 0;
  if (transferred === 0) {
    return "无已转存附件：未改写任何非本插件自有的扩展记录，旧附件全部保留。";
  }
  if (job.value.newAttachmentDisposition === "KEEP_NEW") {
    return "已选择保留已经转存的附件：新附件作为普通附件留在目标策略（保留来源与血统注解），本次新增 URL 台账节点已标记吊销（节点保留）。未改写任何非本插件自有的扩展记录，旧附件全部保留。";
  }
  if (job.value.newAttachmentDisposition === "DELETE_NEW") {
    return "已选择删除已经转存的附件：清理结果见下方附件项（共享存储对象等按规则保留，失败项可重试清理）。未改写任何非本插件自有的扩展记录，旧附件全部保留。";
  }
  return "未改写任何非本插件自有的扩展记录，旧附件全部保留。";
});

const lastHealth = computed(() => job.value?.lastHealthCheck ?? null);
const rollbackWarningsList = computed(() => job.value?.rollbackWarnings ?? []);

const {
  page: rollbackWarningsPage,
  size: rollbackWarningsSize,
  sizeOptions: rollbackWarningsSizeOptions,
  total: rollbackWarningsTotal,
  pagedItems: pagedRollbackWarnings,
  onPageChange: onRollbackWarningsPageChange,
  reset: resetRollbackWarningsPage,
} = useClientPagination(rollbackWarningsList, 10);

watch(
  () => job.value?.rollbackWarnings,
  () => resetRollbackWarningsPage()
);

function oldDispositionLabel(value?: OldAttachmentDisposition | null): string {
  if (value === "KEEP_OLD") return "保留旧附件";
  if (value === "DELETE_OLD") return "删除旧附件";
  return "尚未选择";
}

function newDispositionLabel(value?: NewAttachmentDisposition | null): string {
  if (value === "KEEP_NEW") return "保留已转存附件";
  if (value === "DELETE_NEW") return "删除已转存附件";
  return "尚未选择";
}

/** Completed/aborted jobs never ask for a new-attachment disposition, so "尚未选择" would mislead. */
function newDispositionAuditLabel(value?: NewAttachmentDisposition | null): string {
  if (value) return newDispositionLabel(value);
  const phase = job.value?.phase;
  if (phase === "COMPLETED" || phase === "ABORTED") return "无需处置";
  return "尚未选择";
}

function policyRecheckLabel(state?: string | null): string {
  if (state === "PASSED") return "通过";
  if (state === "FAILED") return "失败";
  if (state === "PENDING") return "待复检";
  return state || "—";
}

// ---------------------------------------------------------------- actions
const abortDescription = computed(() => {
  if (!job.value) return "";
  return `即将强制终止任务 ${job.value.name}（当前阶段：${phaseMeta(job.value.phase).label}）。`;
});

const rescanDescription = computed(() => {
  if (!job.value) return "";
  return `任务 ${job.value.name} 存在因仍被引用而保留的附件。此操作将重新扫描全部公开 API 可读的非排除扩展记录，仅在确认零引用后才删除对应旧/新附件，并记录操作者、时间与原因。`;
});

async function fetchActive() {
  try {
    activeJob.value = await storageMigratorApi.activeJob();
  } catch {
    // Active lock information is supplemental; detail data remains usable.
  }
}

function backToList() {
  void router.push({ name: "StorageMigrator" });
}

async function applyJob(detail: JobDetail) {
  if (!detail?.name || detail.name !== jobName.value) return;
  const previousName = job.value?.name;
  const previousCleanupLock = job.value?.activeLock?.purpose === "CLEANUP_RETRY";
  const previousPhase = job.value?.phase;
  job.value = detail;
  error.value = null;
  loaded.value = true;
  if (previousName !== detail.name || previousPhase !== detail.phase) {
    delete panelOverrides.items;
    delete panelOverrides.rewrite;
  }
  if (
    detail.phase === "ROLLBACK_AWAITING_CONFLICT" &&
    previousPhase !== detail.phase
  ) {
    rewriteStateFilter.value = "ROLLBACK_CONFLICT";
    rewritePage.value = 1;
  } else if (
    previousPhase === "ROLLBACK_AWAITING_CONFLICT" &&
    detail.phase !== previousPhase &&
    rewriteStateFilter.value === "ROLLBACK_CONFLICT"
  ) {
    rewriteStateFilter.value = "";
    rewritePage.value = 1;
  }
  syncPolling();
  await refreshLists();
  if (previousCleanupLock && detail.activeLock?.purpose !== "CLEANUP_RETRY") {
    await fetchActive();
  }
}

async function load() {
  const name = jobName.value;
  if (!name) {
    error.value = normalizeApiError(new Error("缺少任务名称"), "缺少任务名称");
    loaded.value = false;
    return;
  }
  if (!loaded.value) {
    loading.value = true;
  }
  try {
    const detail = await storageMigratorApi.getJob(name, { includeLists: false });
    if (name !== jobName.value) return;
    refreshError.value = null;
    await applyJob(detail);
    void fetchActive();
  } catch (raw) {
    const normalized = normalizeApiError(raw, "任务详情加载失败");
    if (!job.value || job.value.name !== name) {
      error.value = normalized;
      job.value = null;
      loaded.value = false;
      syncPolling();
    } else {
      refreshError.value = normalized;
    }
  } finally {
    if (name === jobName.value) {
      loading.value = false;
      refreshing.value = false;
    }
  }
}

async function refresh() {
  refreshing.value = true;
  refreshError.value = null;
  await load();
  void fetchActive();
}

// ---------------------------------------------------------------- polling
let progressTimer: ReturnType<typeof setInterval> | null = null;
let detailTimer: ReturnType<typeof setInterval> | null = null;
let detailInflight = false;
let progressInflight = false;
let disposed = false;

function stopPolling() {
  if (progressTimer) {
    clearInterval(progressTimer);
    progressTimer = null;
  }
  if (detailTimer) {
    clearInterval(detailTimer);
    detailTimer = null;
  }
}

async function silentRefresh() {
  if (detailInflight || disposed) return;
  const name = jobName.value;
  if (!name) return;
  detailInflight = true;
  try {
    const detail = await storageMigratorApi.getJob(name, { includeLists: false });
    if (disposed || name !== jobName.value) return;
    await applyJob(detail);
  } catch {
    // Background polling failures keep the last rendered detail.
  } finally {
    detailInflight = false;
  }
}

async function pollProgress() {
  if (progressInflight || disposed) return;
  const name = jobName.value;
  if (!name) return;
  progressInflight = true;
  try {
    const snapshot = await storageMigratorApi.getProgress(name);
    if (disposed || name !== jobName.value) return;
    progress.value = snapshot;
    const current = job.value;
    if (current && snapshot.phase && snapshot.phase !== current.phase) {
      void silentRefresh();
    }
  } catch {
    // Progress endpoint is best-effort and read-only.
  } finally {
    progressInflight = false;
  }
}

function syncPolling() {
  if (disposed) return;
  const current = job.value;
  const wantProgress = !!current && shouldPollProgress(current.phase);
  const wantDetail = !!current && shouldPollDetail(current);

  if (!wantProgress) {
    if (progressTimer) {
      clearInterval(progressTimer);
      progressTimer = null;
    }
    progress.value = null;
  } else if (!progressTimer) {
    progressTimer = setInterval(() => {
      void pollProgress();
    }, 1000);
    void pollProgress();
  }

  if (!wantDetail) {
    if (detailTimer) {
      clearInterval(detailTimer);
      detailTimer = null;
    }
  } else if (!detailTimer) {
    detailTimer = setInterval(() => {
      void silentRefresh();
    }, 2000);
  }
}

async function runJobAction(
  key: string,
  action: () => Promise<JobDetail>,
  successMessage?: string
): Promise<boolean> {
  actionLoading.value = key;
  try {
    const detail = await action();
    if (detail?.name) {
      await applyJob(detail);
    }
    if (successMessage) {
      notifySuccess(successMessage);
    }
    void fetchActive();
    return true;
  } catch (raw) {
    notifyApiError(raw);
    return false;
  } finally {
    actionLoading.value = null;
  }
}

async function pauseJob() {
  actionLoading.value = "pause";
  try {
    const detail = await storageMigratorApi.pauseJob(jobName.value);
    await applyJob(detail);
    notifySuccess(
      detail.phase === "PAUSED" ? "任务已暂停" : "已请求暂停，正在等待在途上传结束"
    );
    void fetchActive();
  } catch (raw) {
    notifyApiError(raw);
  } finally {
    actionLoading.value = null;
  }
}

async function resumeJob() {
  await runJobAction("resume", () => storageMigratorApi.resumeJob(jobName.value), "已继续转存");
}

async function retryItem(item: ItemDetail) {
  if (job.value?.phase === "PAUSED") return;
  const ok = await runJobAction(
    actionKey("item-retry", item.name),
    () => storageMigratorApi.retryJob(jobName.value, { itemName: item.name }),
    "已提交重试，正在清理残留并重新上传"
  );
  if (!ok) {
    void silentRefresh();
  }
}

async function retryAllFailed() {
  if (job.value?.phase === "PAUSED") return;
  const ok = await runJobAction(
    "items-retry-all",
    () => storageMigratorApi.retryJob(jobName.value, {}),
    "已提交重试全部失败项，正在清理残留并重新上传"
  );
  if (!ok) {
    void silentRefresh();
  }
}

function openAbandon(item: ItemDetail) {
  abandonScope.value = "item";
  abandonTarget.value = item;
  abandonError.value = null;
  abandonVisible.value = true;
}

function openAbandonAll() {
  abandonScope.value = "all";
  abandonTarget.value = null;
  abandonError.value = null;
  abandonVisible.value = true;
}

async function submitAbandon() {
  const all = abandonScope.value === "all";
  const item = abandonTarget.value;
  if (!all && !item) return;
  abandonLoading.value = true;
  abandonError.value = null;
  try {
    const detail = all
      ? await storageMigratorApi.abandonJob(jobName.value, {})
      : await storageMigratorApi.abandonJob(jobName.value, {
          itemNames: [item!.name],
        });
    await applyJob(detail);
    abandonVisible.value = false;
    abandonTarget.value = null;
    abandonScope.value = "item";
    notifySuccess(
      all
        ? "已放弃全部失败文件，旧附件与源对象保持不变"
        : "已放弃转存该文件，旧附件与源对象保持不变"
    );
    void fetchActive();
  } catch (raw) {
    const normalized = normalizeApiError(raw, "放弃转存失败");
    abandonError.value = normalized.message;
    notifyApiError(normalized);
  } finally {
    abandonLoading.value = false;
  }
}

async function retryRewriteItem(item: RewriteItemDetail) {
  const ok = await runJobAction(
    actionKey("rewrite-retry", item.name),
    () => storageMigratorApi.retryJob(jobName.value, { rewriteItemName: item.name }),
    "已提交重试改写"
  );
  if (!ok) {
    void silentRefresh();
  }
}

async function excludeRewriteItem(item: RewriteItemDetail) {
  const ok = await runJobAction(
    actionKey("rewrite-exclude", item.name),
    () => storageMigratorApi.excludeRewriteItem(jobName.value, item.name),
    "已排除该改写项，不改动目标记录"
  );
  if (!ok) {
    void silentRefresh();
  }
}

async function rollbackRewriteItem(item: RewriteItemDetail) {
  actionLoading.value = actionKey("rewrite-rollback", item.name);
  try {
    await storageMigratorApi.rollbackRewriteItem(jobName.value, item.name, {});
    notifySuccess("已回滚该记录");
    await silentRefresh();
  } catch (raw) {
    const normalized = normalizeApiError(raw, "回滚该记录失败");
    if (normalized.code === ERROR_CODES.ROLLBACK_CONFLICT) {
      notifyWarning("检测到外部修改冲突，请在该改写项中选择「覆盖修改」或「跳过该记录」完成处置");
      await silentRefresh();
    } else {
      notifyApiError(normalized);
      await silentRefresh();
    }
  } finally {
    actionLoading.value = null;
  }
}

async function resolveConflict(payload: { item: RewriteItemDetail; action: ConflictAction }) {
  const { item, action } = payload;
  const ok = await runJobAction(
    actionKey("rewrite-resolve", item.name),
    () =>
      storageMigratorApi.rollbackResolve(jobName.value, {
        rewriteItemName: item.name,
        action,
      }),
    action === "OVERWRITE" ? "已覆盖修改并恢复旧 URL" : "已跳过该记录"
  );
  if (!ok) {
    void silentRefresh();
  }
}

function openCancel() {
  cancelError.value = null;
  cancelVisible.value = true;
}

async function submitRewriteDecision(rewriteReferences: boolean) {
  rewriteDecisionLoading.value = true;
  rewriteDecisionError.value = null;
  try {
    const detail = await storageMigratorApi.rewriteDecision(jobName.value, {
      rewriteReferences,
    });
    await applyJob(detail);
    notifySuccess(
      rewriteReferences
        ? "已选择改写旧链接引用，正在进入改写阶段"
        : "已选择不改写旧链接引用，进入待确认"
    );
    void fetchActive();
  } catch (raw) {
    const normalized = normalizeApiError(raw, "提交改写选择失败");
    rewriteDecisionError.value = normalized.message;
    notifyApiError(normalized);
  } finally {
    rewriteDecisionLoading.value = false;
  }
}

async function submitCancel(disposition: NewAttachmentDisposition) {
  cancelLoading.value = true;
  cancelError.value = null;
  try {
    const detail = await storageMigratorApi.cancelJob(jobName.value, {
      newAttachmentDisposition: disposition,
    });
    cancelVisible.value = false;
    await applyJob(detail);
    notifySuccess("已提交取消任务，正在收敛在途上传");
    void fetchActive();
  } catch (raw) {
    const normalized = normalizeApiError(raw, "取消任务失败");
    cancelError.value = normalized.message;
    notifyApiError(normalized);
  } finally {
    cancelLoading.value = false;
  }
}

function openConfirm() {
  if (!job.value || job.value.phase !== "AWAITING_CONFIRM") return;
  if (hasConflicts.value) {
    notifyWarning("存在尚未处置的回滚冲突改写项，请先在改写项中逐条处置后再确认无误");
    return;
  }
  confirmResult.value = null;
  confirmProgress.value = null;
  confirmError.value = null;
  confirmVisible.value = true;
  void runHealthCheck();
}

let healthProgressTimer: ReturnType<typeof setInterval> | null = null;
let healthProgressInflight = false;
let healthProgressToken = 0;
/** Identifies the current health-check/confirm run; stale runs are ignored. */
let confirmRunSeq = 0;

function stopHealthCheckProgressPolling() {
  healthProgressToken += 1;
  if (healthProgressTimer) {
    clearInterval(healthProgressTimer);
    healthProgressTimer = null;
  }
  healthProgressInflight = false;
}

function stopConfirmRun() {
  confirmRunSeq += 1;
  stopHealthCheckProgressPolling();
  confirmChecking.value = false;
}

function handleConfirmVisibleChange(value: boolean) {
  // The confirm request cannot be cancelled once submitted.
  if (!value && confirmConfirming.value) return;
  confirmVisible.value = value;
  if (!value) {
    stopConfirmRun();
  }
}

async function pollHealthCheckProgress(name: string, token: number) {
  if (healthProgressInflight || disposed || token !== healthProgressToken) return;
  healthProgressInflight = true;
  try {
    const snapshot = await storageMigratorApi.healthCheckProgress(name);
    if (disposed || token !== healthProgressToken || name !== jobName.value) return;
    if (snapshot?.available) {
      confirmProgress.value = snapshot;
    }
  } catch {
    // Progress polling is best-effort; the health check request reports errors.
  } finally {
    if (token === healthProgressToken) {
      healthProgressInflight = false;
    }
  }
}

function startHealthCheckProgressPolling() {
  stopHealthCheckProgressPolling();
  const name = jobName.value;
  if (!name) return;
  const token = healthProgressToken;
  const poll = () => {
    void pollHealthCheckProgress(name, token);
  };
  poll();
  healthProgressTimer = setInterval(poll, 500);
}

async function runHealthCheck() {
  if (!job.value) return;
  const seq = ++confirmRunSeq;
  confirmChecking.value = true;
  confirmError.value = null;
  confirmResult.value = null;
  confirmProgress.value = null;
  startHealthCheckProgressPolling();
  try {
    const result = await storageMigratorApi.healthCheck(jobName.value);
    if (seq !== confirmRunSeq || disposed) return;
    confirmResult.value = result;
  } catch (raw) {
    if (seq !== confirmRunSeq || disposed) return;
    const normalized = normalizeApiError(raw, "健康校验失败");
    confirmError.value = normalized.message;
    notifyApiError(normalized);
    void silentRefresh();
  } finally {
    if (seq === confirmRunSeq) {
      stopHealthCheckProgressPolling();
      confirmChecking.value = false;
    }
  }
}

async function submitConfirm(payload: {
  oldAttachmentDisposition: OldAttachmentDisposition;
  acknowledgeOldLinksWillBreak: boolean;
  acknowledgeUnverifiableHealth: boolean;
}) {
  const seq = ++confirmRunSeq;
  confirmConfirming.value = true;
  confirmError.value = null;
  confirmProgress.value = null;
  startHealthCheckProgressPolling();
  try {
    const detail = await storageMigratorApi.confirmJob(jobName.value, payload);
    if (seq !== confirmRunSeq || disposed) return;
    confirmVisible.value = false;
    await applyJob(detail);
    notifySuccess(
      payload.oldAttachmentDisposition === "KEEP_OLD"
        ? "已确认无误，任务完成"
        : "已确认无误，正在清理旧附件"
    );
    void fetchActive();
  } catch (raw) {
    if (seq !== confirmRunSeq || disposed) return;
    const normalized = normalizeApiError(raw, "确认无误失败");
    confirmError.value = normalized.message;
    notifyApiError(normalized);
    await silentRefresh();
    if (
      normalized.code === ERROR_CODES.CONFIRM_HEALTH_CHECK_FAILED &&
      job.value?.lastHealthCheck
    ) {
      confirmResult.value = job.value.lastHealthCheck;
    }
  } finally {
    if (seq === confirmRunSeq) {
      stopHealthCheckProgressPolling();
      confirmConfirming.value = false;
    }
  }
}

function openRollback() {
  if (!job.value) return;
  rollbackWarnings.value = null;
  rollbackError.value = null;
  rollbackVisible.value = true;
  void loadRollbackWarnings();
}

async function loadRollbackWarnings() {
  rollbackChecking.value = true;
  rollbackError.value = null;
  try {
    rollbackWarnings.value = await storageMigratorApi.getRollbackWarnings(jobName.value);
  } catch (raw) {
    const normalized = normalizeApiError(raw, "旧附件状态检查失败");
    rollbackError.value = normalized.message;
    notifyApiError(normalized);
  } finally {
    rollbackChecking.value = false;
  }
}

async function submitRollback() {
  rollbackSubmitting.value = true;
  rollbackError.value = null;
  try {
    const detail = await storageMigratorApi.rollbackJob(jobName.value);
    rollbackVisible.value = false;
    await applyJob(detail);
    notifySuccess("已提交回滚，正在恢复记录字段");
    void fetchActive();
  } catch (raw) {
    const normalized = normalizeApiError(raw, "回滚任务失败");
    rollbackError.value = normalized.message;
    notifyApiError(normalized);
  } finally {
    rollbackSubmitting.value = false;
  }
}

async function submitRollbackDisposition(disposition: NewAttachmentDisposition) {
  rollbackChoiceLoading.value = true;
  rollbackChoiceError.value = null;
  try {
    const detail = await storageMigratorApi.rollbackDisposition(jobName.value, {
      newAttachmentDisposition: disposition,
    });
    await applyJob(detail);
    notifySuccess(
      disposition === "KEEP_NEW"
        ? "已保留已转存附件，任务已回滚"
        : "已开始清理已转存附件"
    );
    void fetchActive();
  } catch (raw) {
    const normalized = normalizeApiError(raw, "提交已转存附件去留失败");
    rollbackChoiceError.value = normalized.message;
    notifyApiError(normalized);
  } finally {
    rollbackChoiceLoading.value = false;
  }
}

async function runCleanupRetry() {
  if (!job.value || lockBlocksCleanup.value) return;
  await runJobAction(
    actionKey("cleanup", "retry"),
    () => storageMigratorApi.cleanupRetry(jobName.value, {}),
    "已开始重试清理，请稍候查看结果"
  );
  void fetchActive();
}

function openRescan() {
  if (lockBlocksCleanup.value) return;
  rescanError.value = null;
  rescanVisible.value = true;
}

async function submitRescan(payload: { reason: string }) {
  rescanLoading.value = true;
  rescanError.value = null;
  try {
    const detail = await storageMigratorApi.cleanupRetry(jobName.value, {
      includeRetainedReferenced: true,
      confirm: true,
      reason: payload.reason,
    });
    rescanVisible.value = false;
    await applyJob(detail);
    notifySuccess("已提交重新扫描并清理");
    void fetchActive();
  } catch (raw) {
    const normalized = normalizeApiError(raw, "重新扫描并清理失败");
    rescanError.value = normalized.message;
    notifyApiError(normalized);
  } finally {
    rescanLoading.value = false;
  }
}

function openForceFinalize(item: ItemDetail) {
  forceFinalizeItemTarget.value = item;
  forceFinalizeError.value = null;
  forceFinalizeVisible.value = true;
}

async function submitForceFinalize(payload: { target: ForceFinalizeTarget; reason: string }) {
  const item = forceFinalizeItemTarget.value;
  if (!item) return;
  forceFinalizeLoading.value = true;
  forceFinalizeError.value = null;
  try {
    const detail = await storageMigratorApi.forceFinalizeCleanupItem(
      jobName.value,
      item.name,
      {
        confirm: true,
        reason: payload.reason,
        target: payload.target,
      }
    );
    forceFinalizeVisible.value = false;
    forceFinalizeItemTarget.value = null;
    await applyJob(detail);
    notifySuccess("已执行强制兜底清理，存储对象可能残留");
    void fetchActive();
  } catch (raw) {
    const normalized = normalizeApiError(raw, "强制兜底清理失败");
    forceFinalizeError.value = normalized.message;
    notifyApiError(normalized);
  } finally {
    forceFinalizeLoading.value = false;
  }
}

function openForceAbort() {
  forceAbortError.value = null;
  forceAbortVisible.value = true;
}

async function submitForceAbort(payload: { reason: string }) {
  forceAbortLoading.value = true;
  forceAbortError.value = null;
  try {
    const detail = await storageMigratorApi.forceAbortJob(jobName.value, {
      confirm: true,
      reason: payload.reason,
    });
    forceAbortVisible.value = false;
    await applyJob(detail);
    notifySuccess("已强制终止任务");
    void fetchActive();
  } catch (raw) {
    const normalized = normalizeApiError(raw, "强制终止任务失败");
    forceAbortError.value = normalized.message;
    notifyApiError(normalized);
  } finally {
    forceAbortLoading.value = false;
  }
}

function forbidWithConflict() {
  if (!hasConflicts.value) return false;
  notifyWarning("存在尚未处置的回滚冲突改写项，请先在改写项中逐条处置后再确认无误");
  return true;
}

function handleConfirmClick() {
  if (forbidWithConflict()) return;
  openConfirm();
}

function scrollToTestId(testId: string) {
  if (typeof document === "undefined") return;
  const element = document.querySelector<HTMLElement>(`[data-testid="${testId}"]`);
  if (element && typeof element.scrollIntoView === "function") {
    element.scrollIntoView({ behavior: "smooth", block: "start" });
  }
}

function handleHeroAction(kind: StatusActionKind) {
  switch (kind) {
    case "confirm":
      handleConfirmClick();
      break;
    case "resume":
      void resumeJob();
      break;
    case "rewrite-decision":
      scrollToTestId("rewrite-decision-card");
      break;
    case "view-choice":
      scrollToTestId("rollback-choice-card");
      break;
    case "view-conflicts":
      panelOverrides.rewrite = true;
      showConflictsInRewritePanel();
      scrollToTestId("rewrite-card");
      break;
    case "view-failed":
      panelOverrides.items = true;
      scrollToTestId("items-card");
      break;
    case "view-failed-rewrites":
      panelOverrides.rewrite = true;
      rewriteStateFilter.value = "FAILED";
      rewritePage.value = 1;
      void fetchRewriteItems();
      scrollToTestId("rewrite-card");
      break;
  }
}

// ------------------------------------------------------------ lifecycle
onMounted(() => {
  void load();
});

watch(jobName, () => {
  stopPolling();
  resetLists();
  progress.value = null;
  job.value = null;
  loaded.value = false;
  error.value = null;
  refreshError.value = null;
  activeJob.value = { active: false };
  cancelVisible.value = false;
  rewriteDecisionError.value = null;
  confirmVisible.value = false;
  stopConfirmRun();
  confirmConfirming.value = false;
  confirmProgress.value = null;
  rollbackVisible.value = false;
  rescanVisible.value = false;
  forceFinalizeVisible.value = false;
  forceAbortVisible.value = false;
  abandonVisible.value = false;
  void load();
});

onBeforeUnmount(() => {
  disposed = true;
  stopPolling();
  confirmRunSeq += 1;
  stopHealthCheckProgressPolling();
});
</script>

<template>
  <VPageShell>
    <template #header>
      <VPageHeader :title="`任务详情：${jobName}`" :subtitle="phaseSubtitle">
        <template #icon>
          <RiFileList3Line />
        </template>
        <template #actions>
          <div class="sm-detail-actions">
            <NetworkSpeedIndicator v-if="showProgress" />
            <VButton
              size="sm"
              variant="outline"
              data-testid="detail-back-to-list"
              @click="backToList"
            >
              <template #icon>
                <RiArrowLeftLine />
              </template>
              返回任务列表
            </VButton>
            <VButton
              size="sm"
              variant="outline"
              :loading="refreshing"
              data-testid="detail-refresh"
              @click="refresh"
            >
              <template #icon>
                <RiRefreshLine />
              </template>
              刷新
            </VButton>

            <VButton
              v-if="job && canPause"
              size="sm"
              color="primary"
              :loading="actionLoading === 'pause'"
              :disabled="!!actionLoading"
              data-testid="job-pause"
              @click="pauseJob"
            >
              暂停
            </VButton>
            <VButton
              v-if="job && canResume"
              size="sm"
              color="primary"
              :loading="actionLoading === 'resume'"
              :disabled="!!actionLoading"
              data-testid="job-resume"
              @click="resumeJob"
            >
              继续
            </VButton>
            <span
              v-if="job && canConfirm"
              :title="
                hasConflicts
                  ? '存在尚未处置的回滚冲突改写项，请先在改写项中逐条处置'
                  : undefined
              "
            >
              <VButton
                size="sm"
                color="primary"
                :disabled="hasConflicts"
                data-testid="job-confirm"
                @click="handleConfirmClick"
              >
                确认无误
              </VButton>
            </span>
            <VButton
              v-if="job && canCancel"
              size="sm"
              color="danger"
              variant="soft"
              :disabled="!!actionLoading"
              data-testid="job-cancel"
              @click="openCancel"
            >
              取消任务
            </VButton>
            <VButton
              v-if="job && canRollback"
              size="sm"
              color="danger"
              variant="outline"
              :disabled="!!actionLoading"
              data-testid="job-rollback"
              @click="openRollback"
            >
              回滚任务
            </VButton>
            <VButton
              v-if="job && canForceAbort"
              size="sm"
              color="danger"
              variant="soft"
              :disabled="!!actionLoading"
              data-testid="job-force-abort"
              @click="openForceAbort"
            >
              强制终止
            </VButton>
          </div>
        </template>
      </VPageHeader>
    </template>

    <div class="sm-page py-4">
      <div class="sm-content">
        <VCard>
          <LoadingState v-if="loading && !loaded" label="正在加载任务详情…" />

          <ErrorState
            v-else-if="error && !loaded"
            title="任务详情加载失败"
            :message="error.message"
            @retry="load"
          />

          <div v-else-if="job" class="flex flex-col gap-4" data-testid="job-detail">
            <div class="flex flex-wrap items-center gap-2">
              <span class="sm-mono font-medium text-foreground">{{ job.name }}</span>
              <PhaseTag :phase="job.phase" />
              <VTag
                v-if="job.activeLock"
                color="primary"
                variant="soft"
                size="sm"
                dot
                data-testid="detail-lock-tag"
              >
                持有全局锁（{{ lockPurposeLabel(job.activeLock.purpose) }}）
              </VTag>
              <VTag
                v-if="job.pauseRequested && job.phase === 'RUNNING'"
                color="warning"
                variant="soft"
                size="sm"
                data-testid="detail-pause-requested-tag"
              >
                正在暂停，等待在途上传结束
              </VTag>
              <VTag
                v-if="job.activeLock?.purpose === 'CLEANUP_RETRY'"
                color="info"
                variant="soft"
                size="sm"
                dot
                data-testid="detail-cleanup-retry-tag"
              >
                终态清理重试中
              </VTag>
            </div>

            <div class="sm-status-block">
              <JobStatusHero :job="job" :progress="progress" @action="handleHeroAction" />
              <JobPhaseStepper :job="job" />
            </div>

            <div
              v-if="refreshError"
              class="sm-notice sm-notice--danger"
              role="alert"
              data-testid="detail-refresh-error"
            >
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <div class="flex min-w-0 flex-1 flex-col gap-1">
                <span class="font-medium text-foreground">刷新任务详情失败</span>
                <span>{{ refreshError.message }}</span>
              </div>
              <VButton size="sm" variant="outline" @click="refresh">重试</VButton>
            </div>

            <div v-if="error" class="sm-notice sm-notice--danger" role="alert">
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <span>{{ error.message }}</span>
            </div>

            <div
              v-if="job.error"
              class="sm-notice sm-notice--danger"
              role="alert"
              data-testid="job-error-notice"
            >
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <span>
                任务错误<template v-if="job.error.code">（{{ job.error.code }}）</template>：
                {{ job.error.message || "未知原因" }}
              </span>
            </div>

            <div
              v-if="waitingNotice"
              class="sm-notice sm-notice--info"
              role="status"
              data-testid="task-not-finished-notice"
            >
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <span>
                本任务尚未结束，仍持有全局锁，期间不能新建迁移任务{{
                  job.phase === "ROLLBACK_AWAITING_CONFLICT" ||
                  job.phase === "ROLLBACK_AWAITING_CHOICE"
                    ? "；需完成处置选择后任务才结束并释放全局锁"
                    : ""
                }}。
              </span>
            </div>

            <div
              v-if="failedCount > 0 && job && !isTerminalPhase(job.phase)"
              class="sm-notice sm-notice--danger"
              role="status"
              data-testid="gate-notice"
            >
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <span>
                还有 {{ failedCount }} 个失败文件待处理；在失败项全部重试成功或手动放弃之前，不会进入改写、确认或清理阶段，也不会改写或删除任何记录/附件。
              </span>
            </div>

            <details class="sm-more" data-testid="job-details-toggle">
              <summary>
                <span class="sm-more-summary-title">
                  <RiArrowRightSLine />
                  <span>任务信息与审计</span>
                </span>
                <span class="sm-more-hint">策略、计数、创建者、时间与处置记录</span>
              </summary>
              <div class="sm-more-body">
            <div class="sm-chip-row" data-testid="job-summary-chips">
              <span class="sm-chip sm-chip--primary">
                {{ job.sourcePolicyName || "—" }} → {{ job.targetPolicyName || "—" }}
              </span>
              <span class="sm-chip">
                {{ rewriteDecisionLabel(job.rewriteReferences) }}
              </span>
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
                data-testid="failed-count-chip"
              >
                失败 {{ job.failedCount }}
              </span>
              <span v-if="job.abandonedCount > 0" class="sm-chip">
                已放弃 {{ job.abandonedCount }}
              </span>
              <span v-if="job.rewriteReferences" class="sm-chip">
                改写项 {{ job.rewriteItemCount }}（已改写 {{ job.rewrittenCount }}，失败
                {{ job.failedRewriteItemCount }}，已排除 {{ excludedRewriteCount }}）
              </span>
              <span v-if="job.totalBytes !== null && job.totalBytes !== undefined" class="sm-chip">
                已传 {{ formatBytes(job.transferredBytes) }} / {{ formatBytes(job.totalBytes) }}
              </span>
              <span v-else-if="(job.transferredBytes || 0) > 0" class="sm-chip">
                已传 {{ formatBytes(job.transferredBytes) }}
              </span>
              <span v-if="job.oldAttachmentDisposition" class="sm-chip">
                旧附件：{{ job.oldAttachmentDisposition === "DELETE_OLD" ? "删除" : "保留" }}
              </span>
              <span v-if="job.newAttachmentDisposition" class="sm-chip">
                已转存附件：{{ job.newAttachmentDisposition === "DELETE_NEW" ? "删除" : "保留" }}
              </span>
            </div>

            <hr class="sm-divider" />

            <dl class="sm-audit-grid" data-testid="job-audit">
              <div class="sm-audit-row">
                <dt>创建者</dt>
                <dd>{{ job.createdBy || "—" }}</dd>
              </div>
              <div class="sm-audit-row">
                <dt>创建时间</dt>
                <dd>{{ formatDateTime(job.creationTimestamp) }}</dd>
              </div>
              <div class="sm-audit-row">
                <dt>开始时间</dt>
                <dd>{{ formatDateTime(job.startedAt) }}</dd>
              </div>
              <div class="sm-audit-row">
                <dt>结束时间</dt>
                <dd>{{ formatDateTime(job.finishedAt) }}</dd>
              </div>
              <div class="sm-audit-row">
                <dt>旧附件处置</dt>
                <dd>{{ oldDispositionLabel(job.oldAttachmentDisposition) }}</dd>
              </div>
              <div class="sm-audit-row">
                <dt>已转存附件处置</dt>
                <dd>{{ newDispositionAuditLabel(job.newAttachmentDisposition) }}</dd>
              </div>
              <div v-if="job.pausedBy || job.pausedAt" class="sm-audit-row">
                <dt>暂停</dt>
                <dd>{{ job.pausedBy || "—" }} · {{ formatDateTime(job.pausedAt) }}</dd>
              </div>
              <div v-if="job.confirmedBy || job.confirmedAt" class="sm-audit-row">
                <dt>确认无误</dt>
                <dd>{{ job.confirmedBy || "—" }} · {{ formatDateTime(job.confirmedAt) }}</dd>
              </div>
              <div v-if="job.rewriteDecidedBy || job.rewriteDecidedAt" class="sm-audit-row">
                <dt>改写选择</dt>
                <dd>
                  {{ rewriteDecisionLabel(job.rewriteReferences) }} ·
                  {{ job.rewriteDecidedBy || "—" }} · {{ formatDateTime(job.rewriteDecidedAt) }}
                </dd>
              </div>
              <div v-if="job.rollbackStartedBy || job.rollbackStartedAt" class="sm-audit-row">
                <dt>回滚发起</dt>
                <dd>
                  {{ job.rollbackStartedBy || "—" }} · {{ formatDateTime(job.rollbackStartedAt) }}
                </dd>
              </div>
              <div
                v-if="job.rollbackDispositionBy || job.rollbackDispositionAt"
                class="sm-audit-row"
              >
                <dt>回滚后处置</dt>
                <dd>
                  {{ job.rollbackDispositionBy || "—" }} ·
                  {{ formatDateTime(job.rollbackDispositionAt) }}
                </dd>
              </div>
              <div v-if="job.cancelledBy || job.cancelledAt" class="sm-audit-row">
                <dt>取消任务</dt>
                <dd>
                  {{ job.cancelledBy || "—" }} · {{ formatDateTime(job.cancelledAt) }}
                  <template v-if="job.cancelledFromPhase">
                    （来自 {{ phaseMeta(job.cancelledFromPhase).label }}）
                  </template>
                </dd>
              </div>
              <div v-if="job.abortedBy || job.abortedAt" class="sm-audit-row">
                <dt>强制终止</dt>
                <dd>
                  {{ job.abortedBy || "—" }} · {{ formatDateTime(job.abortedAt) }}
                  <template v-if="job.abortedFromPhase">
                    （来自 {{ phaseMeta(job.abortedFromPhase).label }}）
                  </template>
                </dd>
              </div>
              <div v-if="job.abortReason" class="sm-audit-row">
                <dt>终止原因</dt>
                <dd>{{ job.abortReason }}</dd>
              </div>
              <div v-if="job.policyRecheck" class="sm-audit-row">
                <dt>策略复检</dt>
                <dd>
                  {{ policyRecheckLabel(job.policyRecheck.state) }}
                  <template v-if="job.policyRecheck.checkedAt">
                    · {{ formatDateTime(job.policyRecheck.checkedAt) }}
                  </template>
                  <template v-if="(job.policyRecheck.failures || []).length > 0">
                    · 不兼容 {{ job.policyRecheck.failures?.length }} 项
                  </template>
                </dd>
              </div>
              <div v-if="job.activeLock" class="sm-audit-row">
                <dt>全局锁</dt>
                <dd>
                  {{ lockPurposeLabel(job.activeLock.purpose) }}
                  <template v-if="job.activeLock.activeJobName">
                    · {{ job.activeLock.activeJobName }}
                  </template>
                  <template v-if="job.activeLock.createdBy">
                    · {{ job.activeLock.createdBy }}
                  </template>
                </dd>
              </div>
            </dl>
              </div>
            </details>
          </div>
        </VCard>

        <VCard v-if="job && showProgress" data-testid="progress-card">
          <JobProgressPanel :job="job" :progress="progress" />
        </VCard>

        <VCard
          v-if="job && job.phase === 'AWAITING_REWRITE_DECISION'"
          data-testid="rewrite-decision-card"
        >
          <RewriteDecisionPanel
            :job="job"
            :loading="rewriteDecisionLoading"
            :error="rewriteDecisionError"
            @decide="submitRewriteDecision"
          />
        </VCard>

        <VCard v-if="job && job.phase === 'AWAITING_CONFIRM'" data-testid="review-card">
          <section class="sm-detail-section">
            <div class="sm-detail-section-head">
              <div class="min-w-0">
                <h3 class="sm-panel-title">审查与确认</h3>
                <p class="sm-panel-desc">
                  核对改写范围与最近一次健康校验结果，然后点击「确认无误」执行校验并选择旧附件处置方式。
                </p>
              </div>
            </div>

            <div
              v-if="job.rewriteReferences"
              class="sm-notice sm-notice--info"
              role="status"
              data-testid="post-rewrite-image-check-notice"
            >
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <span>
                链接改写已完成，请先访问站点文章、页面等检查图片（封面、正文图片与缩略图）是否可以正常访问；确认显示正常后，再点击「确认无误」按钮继续。
              </span>
            </div>

            <div
              v-if="hasConflicts"
              class="sm-notice sm-notice--danger"
              role="alert"
              data-testid="confirm-conflict-notice"
            >
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <span>
                存在 {{ conflictCount }} 条回滚冲突改写项尚未处置，处置完成前不能确认无误。请在下方改写项中逐条选择「覆盖修改」或「跳过该记录」。
              </span>
            </div>

            <div v-if="lastHealth" class="sm-panel" data-testid="last-health-check">
              <div class="sm-detail-section-head">
                <h4 class="sm-panel-title">最近一次健康校验</h4>
                <div class="sm-chip-row">
                  <VTag :color="lastHealth.passed ? 'success' : 'danger'" variant="soft" size="sm">
                    {{ lastHealth.passed ? "校验通过" : "存在硬失败" }}
                  </VTag>
                  <span class="sm-chip">校验时间 {{ formatDateTime(lastHealth.checkedAt) }}</span>
                  <span class="sm-chip">硬失败 {{ lastHealth.failures?.length || 0 }}</span>
                  <span class="sm-chip">不可验证 {{ lastHealth.unverifiable?.length || 0 }}</span>
                  <span class="sm-chip">警告 {{ lastHealth.warnings?.length || 0 }}</span>
                </div>
              </div>
              <p class="sm-panel-desc mt-2">
                确认时会重新执行完整健康校验并更新该结果；点击「确认无误」可查看失败项、不可验证项、警告与预计清理范围。
              </p>
            </div>

            <details class="sm-more" data-testid="review-scope-details">
              <summary>
                <span class="sm-more-summary-title">
                  <RiArrowRightSLine />
                  <span>改写范围与确认说明</span>
                </span>
                <span class="sm-more-hint">选中后的处置方式与回滚限制</span>
              </summary>
              <div class="sm-more-body">
                <p class="sm-panel-desc">
                  <template v-if="job.rewriteReferences">
                    改写范围：全部公开 API 可读且非排除的扩展记录中的旧链接已原位替换为新 URL（含历史快照、草稿、未发布/回收站记录、评论、菜单、主题与插件设置、第三方插件模型等）；不新建迁移快照，版本历史恢复后同样指向新 URL。Attachment、Secret 与本插件自有数据除外；通过公开 API 读取不到的数据不在改写范围内。
                  </template>
                  <template v-else>
                    未开启链接改写：不会修改任何扩展记录。确认时若选择删除旧附件，需额外确认旧链接将失效。
                  </template>
                </p>
                <div class="sm-notice" role="status">
                  <span class="sm-notice-dot" aria-hidden="true"></span>
                  <span>
                    点击「确认无误」后需在弹窗中明确选择「保留旧的附件」或「删除旧的附件」（无默认值）；确认后将不能一键回滚。
                  </span>
                </div>
              </div>
            </details>
          </section>
        </VCard>

        <VCard
          v-if="job && job.phase === 'ROLLBACK_AWAITING_CONFLICT'"
          data-testid="rollback-conflict-card"
        >
          <section class="sm-detail-section">
            <div class="sm-detail-section-head">
              <div class="min-w-0">
                <h3 class="sm-panel-title">回滚冲突待处理</h3>
                <p class="sm-panel-desc">
                  以下 {{ conflictCount }} 条记录在迁移后被外部修改、字段缺失或不再是字符串，回滚不会自动覆盖。请逐条在下方改写项中选择「覆盖修改」或「跳过该记录」（无默认值）。
                </p>
              </div>
              <div class="flex flex-wrap items-center gap-2">
                <span class="sm-chip">待处置 {{ conflictCount }} 条</span>
                <VButton
                  v-if="rewriteStateFilter !== 'ROLLBACK_CONFLICT'"
                  size="sm"
                  variant="outline"
                  data-testid="show-conflict-rewrite-items"
                  @click="showConflictsInRewritePanel"
                >
                  仅看冲突改写项
                </VButton>
              </div>
            </div>
            <div class="sm-notice sm-notice--warning" role="status">
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <span>
                本任务尚未结束，冲突处置完成前不会进入新附件去留选择，也不会释放全局锁；期间不能新建迁移任务。{{
                  rewriteStateFilter === "ROLLBACK_CONFLICT"
                    ? "下方改写项已按回滚冲突筛选，可逐页处置。"
                    : "可点击「仅看冲突改写项」快速定位并逐页处置。"
                }}
              </span>
            </div>
          </section>
        </VCard>

        <VCard v-if="job && job.phase === 'ROLLBACK_AWAITING_CHOICE'" data-testid="rollback-choice-card">
          <RollbackChoicePanel
            :job="job"
            :items="rollbackItems"
            :items-total="rollbackItemsTotal"
            :items-page="rollbackItemsPage"
            :items-size="rollbackItemsSize"
            :items-loading="rollbackItemsLoading"
            :items-error="rollbackItemsError"
            :loading="rollbackChoiceLoading"
            :error="rollbackChoiceError"
            @confirm="submitRollbackDisposition"
            @items-page-change="handleRollbackItemsPageChange"
            @items-reload="fetchRollbackItems"
          />
        </VCard>

        <VCard v-if="job" data-testid="items-card">
          <JobItemsPanel
            :job="job"
            :items="items"
            :total="itemsTotal"
            :page="itemsPage"
            :size="itemsSize"
            :loading="itemsLoading"
            :error="itemsError"
            :progress="progress"
            :action-loading="actionLoading"
            :open="itemsOpen"
            @retry="retryItem"
            @abandon="openAbandon"
            @retry-all="retryAllFailed"
            @abandon-all="openAbandonAll"
            @force-finalize="openForceFinalize"
            @page-change="handleItemsPageChange"
            @reload="fetchItems"
            @update:open="(value) => (panelOverrides.items = value)"
          />
        </VCard>

        <VCard v-if="job && showRewritePanel" data-testid="rewrite-card">
          <JobRewritePanel
            :job="job"
            :rewrite-items="rewriteItems"
            :total="rewriteTotal"
            :page="rewritePage"
            :size="rewriteSize"
            :state-filter="rewriteStateFilter"
            :loading="rewriteLoading"
            :error="rewriteError"
            :action-loading="actionLoading"
            :open="rewriteOpen"
            @retry="retryRewriteItem"
            @exclude="excludeRewriteItem"
            @rollback-item="rollbackRewriteItem"
            @resolve-conflict="resolveConflict"
            @page-change="handleRewritePageChange"
            @update:state-filter="handleRewriteStateFilter"
            @reload="fetchRewriteItems"
            @update:open="(value) => (panelOverrides.rewrite = value)"
          />
        </VCard>

        <VCard v-if="job && showCleanupActions" data-testid="cleanup-card">
          <section class="sm-detail-section">
            <div class="sm-detail-section-head">
              <div class="min-w-0">
                <h3 class="sm-panel-title">清理与收尾</h3>
                <p class="sm-panel-desc">
                  终态任务存在可重试清理项或因被引用保留的附件，可在此重试清理；清理重试期间临时占用全局锁。
                </p>
              </div>
              <div class="sm-chip-row">
                <span v-if="job.hasPendingCleanup" class="sm-chip">存在待重试清理项</span>
                <span v-if="job.hasRetainedReferenced" class="sm-chip text-warning">
                  存在因被引用保留的附件
                </span>
              </div>
            </div>

            <div
              v-if="cleanupRetryActive"
              class="sm-notice"
              role="status"
              data-testid="cleanup-retry-running"
            >
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <span>正在执行终态清理重试，后台会持续刷新锁心跳；完成后本页自动更新。</span>
            </div>

            <div
              v-if="lockBlocksCleanup && !cleanupRetryActive"
              class="sm-notice sm-notice--warning"
              role="status"
              data-testid="cleanup-lock-blocked"
            >
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <span>{{ cleanupLockReason }}</span>
            </div>

            <div class="sm-detail-actions">
              <span
                v-if="job.hasPendingCleanup"
                :title="lockBlocksCleanup ? cleanupLockReason : undefined"
              >
                <VButton
                  size="sm"
                  variant="outline"
                  :disabled="lockBlocksCleanup || !!actionLoading"
                  :loading="actionLoading === actionKey('cleanup', 'retry')"
                  data-testid="detail-cleanup-retry"
                  @click="runCleanupRetry"
                >
                  重试清理
                </VButton>
              </span>
              <span
                v-if="job.hasRetainedReferenced"
                :title="lockBlocksCleanup ? cleanupLockReason : undefined"
              >
                <VButton
                  size="sm"
                  variant="outline"
                  :disabled="lockBlocksCleanup || !!actionLoading"
                  data-testid="detail-cleanup-rescan"
                  @click="openRescan"
                >
                  重新扫描并清理
                </VButton>
              </span>
            </div>
          </section>
        </VCard>

        <VCard v-if="job && isTerminalPhase(job.phase)" data-testid="terminal-card">
          <section class="sm-detail-section">
            <div class="sm-detail-section-head">
              <div class="min-w-0">
                <h3 class="sm-panel-title">{{ phaseMeta(job.phase).label }} · 任务收尾信息</h3>
                <p class="sm-panel-desc">
                  终态任务不再持有迁移全局锁（清理重试期间除外），可返回列表新建任务。
                </p>
              </div>
              <PhaseTag :phase="job.phase" :show-marker="false" />
            </div>

            <template v-if="job.phase === 'COMPLETED'">
              <div class="sm-notice" role="status" data-testid="completed-panel">
                <span class="sm-notice-dot" aria-hidden="true"></span>
                <span>
                  任务已完成。旧附件处置：{{ oldDispositionLabel(job.oldAttachmentDisposition) }}；
                  旧附件清理结果：{{ oldSummaryLine }}；新附件清理结果：{{ targetSummaryLine }}。
                </span>
              </div>
            </template>

            <template v-else-if="job.phase === 'CANCELLED'">
              <div class="sm-notice" role="status" data-testid="cancelled-panel">
                <span class="sm-notice-dot" aria-hidden="true"></span>
                <span>{{ cancelOutcomeText }}</span>
              </div>
              <p
                v-if="(job.transferredCount || 0) > 0"
                class="sm-panel-desc"
                data-testid="cancelled-cleanup-summary"
              >
                已转存附件清理结果：{{ targetSummaryLine }}。
              </p>
            </template>

            <template v-else-if="job.phase === 'ROLLED_BACK'">
              <div class="sm-notice" role="status" data-testid="rolled-back-panel">
                <span class="sm-notice-dot" aria-hidden="true"></span>
                <span>
                  任务已回滚：已按固化映射逆映射恢复全部已改写记录受影响字段，未删除旧附件与源对象，未修改已恢复的记录字段。
                  已转存附件处置：{{ newDispositionLabel(job.newAttachmentDisposition) }}（新附件清理结果：{{
                    targetSummaryLine
                  }}）。
                </span>
              </div>
              <div
                v-if="rollbackWarningsList.length > 0"
                class="sm-notice sm-notice--warning"
                role="status"
                data-testid="rolled-back-warnings"
              >
                <span class="sm-notice-dot" aria-hidden="true"></span>
                <div class="flex min-w-0 flex-1 flex-col gap-1">
                  <span class="font-medium text-foreground">回滚时记录的旧附件警告：</span>
                  <ul class="m-0 flex list-none flex-col gap-1 p-0">
                    <li
                      v-for="warning in pagedRollbackWarnings"
                      :key="`${warning.itemName}-${warning.attachmentName}`"
                    >
                      <span class="sm-mono">{{ warning.attachmentName }}</span>
                      {{ warning.status === "MISSING" ? "已缺失" : "已变化" }}
                      <template v-if="(warning.changedFields || []).length > 0">
                        （{{ warning.changedFields.join("、") }}）
                      </template>
                    </li>
                  </ul>
                  <div
                    v-if="rollbackWarningsTotal > 0"
                    class="mt-1 flex justify-end"
                    data-testid="rolled-back-warnings-pagination"
                  >
                    <VPagination
                      :page="rollbackWarningsPage"
                      :size="rollbackWarningsSize"
                      :total="rollbackWarningsTotal"
                      :size-options="rollbackWarningsSizeOptions"
                      @change="onRollbackWarningsPageChange"
                    />
                  </div>
                </div>
              </div>
            </template>

            <template v-else-if="job.phase === 'ABORTED'">
              <div class="sm-notice sm-notice--danger" role="alert" data-testid="aborted-panel">
                <span class="sm-notice-dot" aria-hidden="true"></span>
                <div class="flex min-w-0 flex-1 flex-col gap-1">
                  <span class="font-medium text-foreground">
                    管理员已强制终止任务（操作者：{{ job.abortedBy || "—" }}，时间：{{
                      formatDateTime(job.abortedAt)
                    }}<template v-if="job.abortedFromPhase">，终止时阶段：{{ phaseMeta(job.abortedFromPhase).label }}</template>）。
                  </span>
                  <span v-if="job.abortReason">终止原因：{{ job.abortReason }}</span>
                  <span>
                    强制终止不会自动恢复扩展记录、不会删除附件，也不提供确认与回滚；未收敛残留与可重试清理项可在上方「清理与收尾」中重试清理，强制兜底清理后存储对象可能残留。
                  </span>
                </div>
              </div>
            </template>
          </section>
        </VCard>
      </div>
    </div>

    <CancelJobModal
      v-if="job"
      :visible="cancelVisible"
      :job="job"
      :loading="cancelLoading"
      :error="cancelError"
      @update:visible="(value) => (cancelVisible = value)"
      @confirm="submitCancel"
    />

    <ReasonConfirmModal
      :visible="abandonVisible"
      :title="
        abandonScope === 'all'
          ? `全部放弃转存（${failedCount} 个失败文件）`
          : `放弃转存：${abandonTarget?.sourceSnapshot?.displayName || abandonTarget?.attachmentName || ''}`
      "
      :description="
        abandonScope === 'all'
          ? '放弃全部失败文件后，这些项将标记为「已放弃」，旧附件保持源策略、旧 URL 与源对象不变；若全部附件项均放弃且无已转存附件，任务将以已取消（无变更）收尾。'
          : '放弃转存该文件后，该项将标记为「已放弃」，旧附件保持源策略、旧 URL 与源对象不变；若全部附件项均放弃且无已转存附件，任务将以已取消（无变更）收尾。'
      "
      :confirm-label="abandonScope === 'all' ? '确认全部放弃' : '放弃转存'"
      :checkbox-label="
        abandonScope === 'all'
          ? '我确认放弃全部失败文件，并了解旧附件与源对象保持不变'
          : '我确认放弃转存该文件，并了解旧附件与源对象保持不变'
      "
      :require-reason="false"
      risk-text="失败残留的新附件将尽力清理（清理失败仅记录，不阻塞放弃操作）。"
      :loading="abandonLoading"
      :error="abandonError"
      @update:visible="(value) => (abandonVisible = value)"
      @confirm="submitAbandon"
    />

    <ConfirmJobModal
      v-if="job"
      :visible="confirmVisible"
      :job="job"
      :result="confirmResult"
      :progress="confirmProgress"
      :checking="confirmChecking"
      :confirming="confirmConfirming"
      :error="confirmError"
      @update:visible="handleConfirmVisibleChange"
      @recheck="runHealthCheck"
      @confirm="submitConfirm"
    />

    <RollbackJobModal
      v-if="job"
      :visible="rollbackVisible"
      :job="job"
      :warnings="rollbackWarnings"
      :checking="rollbackChecking"
      :submitting="rollbackSubmitting"
      :error="rollbackError"
      @update:visible="(value) => (rollbackVisible = value)"
      @recheck="loadRollbackWarnings"
      @confirm="submitRollback"
    />

    <ReasonConfirmModal
      :visible="rescanVisible"
      title="重新扫描并清理"
      :description="rescanDescription"
      confirm-label="重新扫描并清理"
      checkbox-label="我确认重新扫描全部非排除记录，并了解清理操作不可恢复"
      reason-label="操作原因"
      reason-placeholder="请填写重新扫描并清理的原因（必填，将写入应用日志）"
      risk-text="该操作会重新扫描全部公开 API 可读的非排除扩展记录，仅在确认零引用后才删除对应旧/新附件；仍被引用的附件会继续保持保留状态。未注册孤儿扩展、磁盘主题模板文件、外站嵌入与外部搜索索引不在扫描范围内。"
      :loading="rescanLoading"
      :error="rescanError"
      @update:visible="(value) => (rescanVisible = value)"
      @confirm="submitRescan"
    />

    <ForceFinalizeModal
      :visible="forceFinalizeVisible"
      :item="forceFinalizeItemTarget"
      :loading="forceFinalizeLoading"
      :error="forceFinalizeError"
      @update:visible="(value) => (forceFinalizeVisible = value)"
      @confirm="submitForceFinalize"
    />

    <ReasonConfirmModal
      :visible="forceAbortVisible"
      :title="`强制终止任务：${jobName}`"
      :description="abortDescription"
      confirm-label="强制终止任务"
      checkbox-label="我确认强制终止该任务，并已告知相关管理员"
      reason-label="终止原因"
      reason-placeholder="请填写强制终止的原因（必填，将记录在任务审计信息中）"
      risk-text="强制终止会立即停止调度并尽量取消在途上传/清理，任务将被标记为「已强制终止（ABORTED）」。该操作不会改写任何扩展记录，也不会删除任何附件；未完成的清理项会回到待清理状态，可在任务结束后使用「重试清理」继续处理。"
      :loading="forceAbortLoading"
      :error="forceAbortError"
      @update:visible="(value) => (forceAbortVisible = value)"
      @confirm="submitForceAbort"
    />
  </VPageShell>
</template>
