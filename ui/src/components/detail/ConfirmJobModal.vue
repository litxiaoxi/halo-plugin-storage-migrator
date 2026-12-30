<script setup lang="ts">
import { VButton, VModal, VTag, VPagination } from "@halo-dev/components";
import { computed, ref, watch } from "vue";
import type {
  HealthCheckProgress,
  HealthCheckResult,
  JobDetail,
  OldAttachmentDisposition,
} from "@/api/types";
import { formatDateTime, formatModelRef } from "@/utils/format";
import { useClientPagination } from "@/utils/pagination";

const props = withDefaults(
  defineProps<{
    visible: boolean;
    job: JobDetail;
    result: HealthCheckResult | null;
    progress?: HealthCheckProgress | null;
    checking?: boolean;
    confirming?: boolean;
    error?: string | null;
  }>(),
  {
    progress: null,
    checking: false,
    confirming: false,
    error: null,
  }
);

const emit = defineEmits<{
  (e: "update:visible", value: boolean): void;
  (e: "recheck"): void;
  (
    e: "confirm",
    payload: {
      oldAttachmentDisposition: OldAttachmentDisposition;
      acknowledgeOldLinksWillBreak: boolean;
      acknowledgeUnverifiableHealth: boolean;
    }
  ): void;
}>();

const disposition = ref<OldAttachmentDisposition | "">("");
const ackUnverifiable = ref(false);
const ackOldLinksBreak = ref(false);

watch(
  () => props.visible,
  (visible) => {
    if (visible) {
      disposition.value = "";
      ackUnverifiable.value = false;
      ackOldLinksBreak.value = false;
    }
  }
);

const failures = computed(() => props.result?.failures ?? []);
const unverifiable = computed(() => props.result?.unverifiable ?? []);
const warnings = computed(() => props.result?.warnings ?? []);
const residualReferences = computed(() => props.result?.residualReferences ?? []);
const oldAttachmentChanges = computed(() => props.result?.oldAttachmentChanges ?? []);
const cleanupPreview = computed(() => props.result?.cleanupPreview);

const MODAL_PAGE_SIZE = 10;
const MODAL_SIZE_OPTIONS = [10, 20, 50];

const {
  page: failuresPage,
  size: failuresSize,
  sizeOptions: failuresSizeOptions,
  total: failuresTotal,
  pagedItems: pagedFailures,
  onPageChange: onFailuresPageChange,
  reset: resetFailures,
} = useClientPagination(failures, MODAL_PAGE_SIZE, MODAL_SIZE_OPTIONS);
const {
  page: unverifiablePage,
  size: unverifiableSize,
  sizeOptions: unverifiableSizeOptions,
  total: unverifiableTotal,
  pagedItems: pagedUnverifiable,
  onPageChange: onUnverifiablePageChange,
  reset: resetUnverifiable,
} = useClientPagination(unverifiable, MODAL_PAGE_SIZE, MODAL_SIZE_OPTIONS);

interface CleanupTag {
  key: string;
  text: string;
  color: "neutral" | "warning";
}

const cleanupTags = computed<CleanupTag[]>(() => {
  const preview = cleanupPreview.value;
  if (!preview) return [];
  return [
    ...(preview.estimatedDelete || []).map((name) => ({
      key: `delete-${name}`,
      text: `删除 ${name}`,
      color: "neutral" as const,
    })),
    ...(preview.estimatedRetainReferenced || []).map((name) => ({
      key: `ref-${name}`,
      text: `引用保留 ${name}`,
      color: "warning" as const,
    })),
    ...(preview.estimatedRetainSharedObject || []).map((name) => ({
      key: `shared-${name}`,
      text: `共享对象保留 ${name}`,
      color: "warning" as const,
    })),
    ...(preview.estimatedPolicyMissing || []).map((name) => ({
      key: `missing-${name}`,
      text: `策略缺失 ${name}`,
      color: "warning" as const,
    })),
  ];
});
const {
  page: cleanupTagsPage,
  size: cleanupTagsSize,
  sizeOptions: cleanupTagsSizeOptions,
  total: cleanupTagsTotal,
  pagedItems: pagedCleanupTags,
  onPageChange: onCleanupTagsPageChange,
  reset: resetCleanupTags,
} = useClientPagination(cleanupTags, MODAL_PAGE_SIZE, MODAL_SIZE_OPTIONS);

const residualItems = computed(() => {
  const fromWarnings = warnings.value.filter((warning) => warning.kind === "RESIDUAL_REFERENCE");
  if (fromWarnings.length > 0) {
    return fromWarnings.map((warning, index) => ({
      key: `${index}-${warning.record?.name ?? ""}`,
      message: warning.message || "记录仍引用旧附件 URL",
      model: warning.record ? formatModelRef(warning.record) : "",
      name: warning.record?.name || "",
      fields: warning.fields ?? [],
    }));
  }
  return residualReferences.value.map((reference) => ({
    key: `${reference.record.group ?? ""}/${reference.record.kind}/${reference.record.name}`,
    message: "记录仍引用旧附件 URL",
    model: formatModelRef(reference.record),
    name: reference.record.name,
    fields: reference.fields ?? [],
  }));
});

const oldChangeItems = computed(() => {
  const fromWarnings = warnings.value.filter(
    (warning) => warning.kind === "OLD_ATTACHMENT_CHANGED"
  );
  if (fromWarnings.length > 0) {
    return fromWarnings.map((warning, index) => ({
      key: `${index}-${warning.itemName ?? warning.attachmentName ?? ""}`,
      message: warning.message || "旧附件在迁移期间发生缺失或变化",
      attachmentName: warning.attachmentName || "",
      status: warning.status || "CHANGED",
      changedFields: warning.changedFields ?? [],
    }));
  }
  return oldAttachmentChanges.value.map((change) => ({
    key: `${change.itemName}-${change.attachmentName}`,
    message: `旧附件 ${change.status === "MISSING" ? "已缺失" : "已变化"}`,
    attachmentName: change.attachmentName,
    status: change.status,
    changedFields: change.changedFields ?? [],
  }));
});

const {
  page: residualPage,
  size: residualSize,
  sizeOptions: residualSizeOptions,
  total: residualTotal,
  pagedItems: pagedResidual,
  onPageChange: onResidualPageChange,
  reset: resetResidual,
} = useClientPagination(
  computed(() => residualItems.value),
  MODAL_PAGE_SIZE,
  MODAL_SIZE_OPTIONS
);
const {
  page: oldChangePage,
  size: oldChangeSize,
  sizeOptions: oldChangeSizeOptions,
  total: oldChangeTotal,
  pagedItems: pagedOldChanges,
  onPageChange: onOldChangePageChange,
  reset: resetOldChanges,
} = useClientPagination(
  computed(() => oldChangeItems.value),
  MODAL_PAGE_SIZE,
  MODAL_SIZE_OPTIONS
);

watch(
  () => props.result,
  () => {
    resetFailures();
    resetUnverifiable();
    resetResidual();
    resetOldChanges();
    resetCleanupTags();
  }
);

const scanScopeMessage = computed(() => {
  const warning = warnings.value.find((item) => item.kind === "SCAN_SCOPE");
  if (warning?.message) return warning.message;
  if (props.job.rewriteReferences) {
    return "改写与扫描覆盖全部公开 API 可读且非排除的扩展记录（含全部状态、历史快照、评论、菜单、主题与插件设置、第三方插件模型等）；不新建迁移快照；排除 Attachment、Secret 与本插件自有数据；未注册孤儿扩展、磁盘主题模板文件、外站嵌入与外部搜索索引不在范围内。";
  }
  return "扫描公开 API 可读取的全部扩展记录（全部状态、历史快照、评论、菜单、主题与插件设置、第三方插件模型等），排除 Attachment、Secret 与本插件自有数据；未注册孤儿扩展、磁盘主题模板文件、外站嵌入与外部搜索索引不在范围。";
});

const hasFailures = computed(() => failures.value.length > 0);

const activeProgress = computed<HealthCheckProgress | null>(() =>
  props.checking || props.confirming ? props.progress ?? null : null
);

const progressRunning = computed(() => !!activeProgress.value?.running);

const progressTitle = computed(() =>
  props.confirming ? "正在重新校验并确认，请稍候…" : "正在执行健康校验，请稍候…"
);

const progressStageLabel = computed(() =>
  progressRunning.value ? activeProgress.value?.stageLabel || "" : ""
);

const progressPercent = computed<number | null>(() => {
  const progress = activeProgress.value;
  if (!progressRunning.value || !progress) return null;
  if (typeof progress.percent === "number" && Number.isFinite(progress.percent)) {
    return Math.max(0, Math.min(100, Math.round(progress.percent * 10) / 10));
  }
  if (progress.total > 0) {
    return Math.max(
      0,
      Math.min(100, Math.round((progress.processed * 1000) / progress.total) / 10)
    );
  }
  return null;
});

const progressCounts = computed(() => {
  const progress = activeProgress.value;
  if (!progressRunning.value || !progress || progress.total <= 0) return "";
  return `${progress.processed} / ${progress.total}`;
});

const needUnverifiableAck = computed(() => unverifiable.value.length > 0);

const needOldLinksBreakAck = computed(
  () => disposition.value === "DELETE_OLD" && !props.job.rewriteReferences
);

const canConfirm = computed(
  () =>
    !!props.result &&
    !props.checking &&
    !props.confirming &&
    !hasFailures.value &&
    disposition.value !== "" &&
    (!needUnverifiableAck.value || ackUnverifiable.value) &&
    (!needOldLinksBreakAck.value || ackOldLinksBreak.value)
);

function close() {
  if (props.confirming) return;
  emit("update:visible", false);
}

function submit() {
  if (!canConfirm.value || disposition.value === "") return;
  emit("confirm", {
    oldAttachmentDisposition: disposition.value,
    acknowledgeOldLinksWillBreak: ackOldLinksBreak.value,
    acknowledgeUnverifiableHealth: ackUnverifiable.value,
  });
}
</script>

<template>
  <VModal
    :visible="visible"
    title="确认无误"
    width="760px"
    mount-to-body
    @update:visible="(value) => emit('update:visible', value)"
    @close="close"
  >
    <div class="sm-modal-content" data-testid="confirm-modal">
      <p class="sm-modal-desc">
        确认无误前会执行完整健康校验（校验新附件记录与可达性、二次引用扫描、旧附件状态检查）。
        存在硬失败项时不能确认；确认后将不能一键回滚，请仔细核对结果后再选择旧附件处置方式。
      </p>

      <div
        v-if="job.rewriteReferences"
        class="sm-notice sm-notice--info"
        role="status"
        data-testid="confirm-image-check-notice"
      >
        <span class="sm-notice-dot" aria-hidden="true"></span>
        <span>
          链接改写已完成，请先检查站点文章、页面中的图片是否可以正常访问，确认无误后再点击「确认无误」按钮。
        </span>
      </div>

      <div
        v-if="checking || confirming"
        class="sm-notice"
        role="status"
        data-testid="confirm-checking"
      >
        <span class="sm-notice-dot" aria-hidden="true"></span>
        <div class="flex min-w-0 flex-1 flex-col gap-2">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <span class="font-medium text-foreground">{{ progressTitle }}</span>
            <span
              v-if="progressCounts"
              class="sm-chip"
              data-testid="confirm-progress-count"
            >
              {{ progressCounts }}
            </span>
          </div>
          <template v-if="progressStageLabel">
            <span data-testid="confirm-progress-stage">{{ progressStageLabel }}</span>
            <div
              class="sm-progress-track sm-progress-mini"
              role="progressbar"
              aria-valuemin="0"
              aria-valuemax="100"
              :aria-valuenow="progressPercent ?? undefined"
              data-testid="confirm-progress-bar"
            >
              <div
                v-if="progressPercent !== null"
                class="sm-progress-fill"
                :style="{ width: `${progressPercent}%` }"
              />
              <div v-else class="sm-progress-fill sm-progress-fill--indeterminate" />
            </div>
          </template>
          <span v-else class="sm-panel-desc">请稍候，校验完成后会在此显示结果。</span>
        </div>
      </div>

      <template v-if="result">
        <section class="sm-panel sm-panel--plain" data-testid="health-summary">
          <div class="sm-detail-section-head">
            <h3 class="sm-panel-title">健康校验结果</h3>
            <div class="sm-chip-row">
              <VTag
                :color="hasFailures ? 'danger' : 'success'"
                variant="soft"
                size="sm"
                data-testid="health-passed-tag"
              >
                {{ hasFailures ? "存在硬失败" : "校验通过" }}
              </VTag>
              <span class="sm-chip">校验时间 {{ formatDateTime(result.checkedAt) }}</span>
              <span class="sm-chip" :class="failures.length > 0 ? 'text-danger' : ''">
                硬失败 {{ failures.length }}
              </span>
              <span class="sm-chip">不可验证 {{ unverifiable.length }}</span>
              <span class="sm-chip">警告 {{ warnings.length }}</span>
            </div>
          </div>

          <div
            v-if="hasFailures"
            class="sm-notice sm-notice--danger mt-3"
            role="alert"
            data-testid="health-failures"
          >
            <span class="sm-notice-dot" aria-hidden="true"></span>
            <div class="flex min-w-0 flex-1 flex-col gap-1">
              <span class="font-medium text-foreground">
                存在硬失败项，无法确认无误，也不会删除旧附件或进入清理。请先回滚或恢复后重新校验。
              </span>
              <ul class="m-0 flex list-none flex-col gap-1 p-0">
                <li v-for="issue in pagedFailures" :key="`${issue.itemName}-${issue.code}`">
                  <span class="sm-code">{{ issue.code }}</span>
                  {{ issue.attachmentName }}（{{ issue.itemName }}）：{{ issue.reason }}
                </li>
              </ul>
              <div
                v-if="failuresTotal > 0"
                class="mt-1 flex justify-end"
                data-testid="failures-pagination"
              >
                <VPagination
                  :page="failuresPage"
                  :size="failuresSize"
                  :total="failuresTotal"
                  :size-options="failuresSizeOptions"
                  @change="onFailuresPageChange"
                />
              </div>
            </div>
          </div>

          <div
            v-if="needUnverifiableAck"
            class="sm-notice sm-notice--warning mt-3"
            role="status"
            data-testid="health-unverifiable"
          >
            <span class="sm-notice-dot" aria-hidden="true"></span>
            <div class="flex min-w-0 flex-1 flex-col gap-2">
              <span class="font-medium text-foreground">
                以下新链接无法验证（403/405/429/5xx/超时等），按转存成功处理；需管理员复核并显式确认后继续：
              </span>
              <ul class="m-0 flex list-none flex-col gap-1 p-0">
                <li v-for="issue in pagedUnverifiable" :key="`${issue.itemName}-${issue.code}`">
                  <span class="sm-code">{{ issue.code }}</span>
                  {{ issue.attachmentName }}（{{ issue.itemName }}）：{{ issue.reason }}
                </li>
              </ul>
              <div
                v-if="unverifiableTotal > 0"
                class="flex justify-end"
                data-testid="unverifiable-pagination"
              >
                <VPagination
                  :page="unverifiablePage"
                  :size="unverifiableSize"
                  :total="unverifiableTotal"
                  :size-options="unverifiableSizeOptions"
                  @change="onUnverifiablePageChange"
                />
              </div>
              <label class="sm-check">
                <input
                  v-model="ackUnverifiable"
                  type="checkbox"
                  :disabled="checking || confirming || hasFailures"
                  data-testid="ack-unverifiable"
                />
                <span>我已知悉以上不可验证项，并确认继续</span>
              </label>
            </div>
          </div>
        </section>

        <section class="sm-panel sm-panel--plain" data-testid="health-warnings">
          <h3 class="sm-panel-title">警告与扫描范围</h3>

          <div v-if="residualItems.length > 0" class="mt-2 flex flex-col gap-1" data-testid="residual-references">
            <span class="sm-label">仍引用旧附件 URL 的记录（选择删除旧附件时将因被引用保留）：</span>
            <ul class="sm-field-list">
              <li v-for="item in pagedResidual" :key="item.key">
                <span class="sm-mono">{{ item.model }}</span>
                <span class="sm-mono">{{ item.name }}</span>
                <span class="sm-code" v-for="path in item.fields" :key="path">{{ path }}</span>
              </li>
            </ul>
            <div
              v-if="residualTotal > 0"
              class="flex justify-end"
              data-testid="residual-pagination"
            >
              <VPagination
                :page="residualPage"
                :size="residualSize"
                :total="residualTotal"
                :size-options="residualSizeOptions"
                @change="onResidualPageChange"
              />
            </div>
          </div>

          <div v-if="oldChangeItems.length > 0" class="mt-2 flex flex-col gap-1" data-testid="old-attachment-changes">
            <span class="sm-label">旧附件状态变化：</span>
            <ul class="sm-field-list">
              <li v-for="item in pagedOldChanges" :key="item.key">
                <span class="sm-mono">{{ item.attachmentName }}</span>
                <VTag
                  :color="item.status === 'MISSING' ? 'danger' : 'warning'"
                  variant="soft"
                  size="sm"
                >
                  {{ item.status === "MISSING" ? "已缺失" : "已变化" }}
                </VTag>
                <span v-if="item.changedFields.length > 0">
                  变更字段：{{ item.changedFields.join("、") }}
                </span>
              </li>
            </ul>
            <div
              v-if="oldChangeTotal > 0"
              class="flex justify-end"
              data-testid="old-changes-pagination"
            >
              <VPagination
                :page="oldChangePage"
                :size="oldChangeSize"
                :total="oldChangeTotal"
                :size-options="oldChangeSizeOptions"
                @change="onOldChangePageChange"
              />
            </div>
          </div>

          <p class="sm-panel-desc mt-2" data-testid="health-scan-scope">{{ scanScopeMessage }}</p>
        </section>

        <section class="sm-panel" data-testid="cleanup-preview">
          <h3 class="sm-panel-title">预计清理范围（只读估算）</h3>
          <div class="sm-detail-grid sm-detail-grid--stats mt-2">
            <div class="sm-stat">
              <span class="sm-stat-label">预计删除旧附件</span>
              <span class="sm-stat-value">{{ (cleanupPreview?.estimatedDelete || []).length }}</span>
            </div>
            <div class="sm-stat">
              <span class="sm-stat-label">预计因被引用保留</span>
              <span class="sm-stat-value">
                {{ (cleanupPreview?.estimatedRetainReferenced || []).length }}
              </span>
            </div>
            <div class="sm-stat">
              <span class="sm-stat-label">预计因共享对象保留</span>
              <span class="sm-stat-value">
                {{ (cleanupPreview?.estimatedRetainSharedObject || []).length }}
              </span>
            </div>
            <div class="sm-stat">
              <span class="sm-stat-label">预计旧策略缺失不删除</span>
              <span class="sm-stat-value">
                {{ (cleanupPreview?.estimatedPolicyMissing || []).length }}
              </span>
            </div>
          </div>
          <div v-if="cleanupTagsTotal > 0" class="sm-chip-row mt-2">
            <VTag
              v-for="tag in pagedCleanupTags"
              :key="tag.key"
              :color="tag.color"
              variant="soft"
              size="sm"
            >
              {{ tag.text }}
            </VTag>
          </div>
          <div
            v-if="cleanupTagsTotal > 0"
            class="mt-1 flex justify-end"
            data-testid="cleanup-preview-pagination"
          >
            <VPagination
              :page="cleanupTagsPage"
              :size="cleanupTagsSize"
              :total="cleanupTagsTotal"
              :size-options="cleanupTagsSizeOptions"
              @change="onCleanupTagsPageChange"
            />
          </div>
          <p class="sm-panel-desc mt-2" data-testid="cleanup-scan-scope">
            {{ cleanupPreview?.scanScopeNote || scanScopeMessage }}
          </p>
        </section>

        <fieldset class="sm-radio-group">
          <legend class="sm-label">旧附件处置（必选，无默认值）</legend>
          <label
            class="sm-radio-card"
            :class="{ 'sm-radio-card--checked': disposition === 'KEEP_OLD' }"
          >
            <input
              v-model="disposition"
              type="radio"
              name="confirm-old-attachment-disposition"
              value="KEEP_OLD"
              :disabled="checking || confirming || hasFailures"
              data-testid="confirm-disposition-KEEP_OLD"
            />
            <span class="sm-radio-text">
              <span class="sm-radio-title">保留旧的附件</span>
              <span class="sm-radio-desc">旧附件记录与源存储对象全部保留，任务直接完成。</span>
            </span>
          </label>
          <label
            class="sm-radio-card"
            :class="{ 'sm-radio-card--checked': disposition === 'DELETE_OLD' }"
          >
            <input
              v-model="disposition"
              type="radio"
              name="confirm-old-attachment-disposition"
              value="DELETE_OLD"
              :disabled="checking || confirming || hasFailures"
              data-testid="confirm-disposition-DELETE_OLD"
            />
            <span class="sm-radio-text">
              <span class="sm-radio-title">删除旧的附件</span>
              <span class="sm-radio-desc">
                按上述清理规则删除旧附件记录与源存储对象；开启改写时仅零引用者会被删除，未开启改写时为全部成功转存者。
                删除不可恢复，清理结果逐项记录且失败项可在任务结束后重试。
              </span>
            </span>
          </label>
        </fieldset>

        <div
          v-if="needOldLinksBreakAck"
          class="sm-modal-risk"
          data-testid="old-links-break-warning"
        >
          <strong>旧链接失效风险：</strong>
          本任务未开启链接改写，选择删除旧的附件后，站点内仍引用旧链接的内容将立即失效。
          <label class="sm-check mt-2">
            <input
              v-model="ackOldLinksBreak"
              type="checkbox"
              :disabled="checking || confirming || hasFailures"
              data-testid="ack-old-links-break"
            />
            <span>我确认已了解旧链接将失效，并继续删除旧附件</span>
          </label>
        </div>
      </template>

      <div v-if="error" class="sm-modal-error" role="alert" data-testid="confirm-error">
        {{ error }}
      </div>
    </div>
    <template #footer>
      <div class="flex flex-wrap justify-end gap-2">
        <VButton :disabled="confirming" @click="close">暂不确认</VButton>
        <VButton
          size="sm"
          variant="outline"
          :disabled="checking || confirming"
          data-testid="confirm-recheck"
          @click="emit('recheck')"
        >
          重新校验
        </VButton>
        <VButton
          color="primary"
          :disabled="!canConfirm"
          :loading="confirming"
          data-testid="confirm-submit"
          @click="submit"
        >
          确认无误
        </VButton>
      </div>
    </template>
  </VModal>
</template>
