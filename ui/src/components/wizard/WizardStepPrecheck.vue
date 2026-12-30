<script setup lang="ts">
import { VButton, VTag, VPagination } from "@halo-dev/components";
import { computed, watch } from "vue";
import type { MigrationApiError } from "@/api/errors";
import type { PrecheckItem, PrecheckResponse, SourceWarning } from "@/api/types";
import EmptyState from "@/components/common/EmptyState.vue";
import ErrorState from "@/components/common/ErrorState.vue";
import LoadingState from "@/components/common/LoadingState.vue";
import { formatDateTime } from "@/utils/format";
import { useClientPagination } from "@/utils/pagination";
import { describePolicyConstraints, validatorSourceLabel } from "@/utils/policy";

const props = defineProps<{
  loading: boolean;
  error: MigrationApiError | null;
  result: PrecheckResponse | null;
  acceptedNames: string[];
  selectedCount: number;
  loadingLabel?: string;
}>();

const emit = defineEmits<{
  (e: "update:accepted-names", value: string[]): void;
  (e: "retry"): void;
}>();

const acceptedSet = computed(() => new Set(props.acceptedNames));

const items = computed<PrecheckItem[]>(() => props.result?.items ?? []);

const {
  page,
  size,
  sizeOptions,
  total,
  pagedItems,
  onPageChange,
  reset: resetPage,
} = useClientPagination(items, 10);

const sourceWarnings = computed(() => props.result?.sourceWarnings ?? []);
const {
  page: warningsPage,
  size: warningsSize,
  sizeOptions: warningsSizeOptions,
  total: warningsTotal,
  pagedItems: pagedWarnings,
  onPageChange: onWarningsPageChange,
  reset: resetWarningsPage,
} = useClientPagination(sourceWarnings, 10);

watch(
  () => props.result,
  () => {
    resetPage();
    resetWarningsPage();
  }
);

const compatibleItems = computed(() =>
  items.value.filter((item) => item.result === "COMPATIBLE")
);

const compatibleCount = computed(() => compatibleItems.value.length);

const incompatibleCount = computed(
  () => props.result?.summary?.incompatible ?? items.value.length - compatibleItems.value.length
);

const allCompatibleSelected = computed(
  () =>
    compatibleItems.value.length > 0 &&
    compatibleItems.value.every((item) => acceptedSet.value.has(item.attachmentName))
);

const conflictLines = computed<string[]>(() => {
  const conflicts = props.error?.details?.conflicts;
  if (!Array.isArray(conflicts)) return [];
  return conflicts
    .map((entry) => {
      if (typeof entry !== "object" || entry === null) return "";
      const conflict = entry as { oldUrl?: unknown; attachmentNames?: unknown };
      const oldUrl = typeof conflict.oldUrl === "string" ? conflict.oldUrl : "";
      const names = Array.isArray(conflict.attachmentNames)
        ? conflict.attachmentNames.filter((value): value is string => typeof value === "string")
        : [];
      if (!oldUrl && names.length === 0) return "";
      return `${oldUrl} ← ${names.join("、")}`;
    })
    .filter(Boolean);
});

function displayNameFor(attachmentName: string): string {
  const item = items.value.find((entry) => entry.attachmentName === attachmentName);
  return item?.displayName || attachmentName;
}

function warningsFor(attachmentName: string): SourceWarning[] {
  return (props.result?.sourceWarnings ?? []).filter(
    (warning) => warning.attachmentName === attachmentName
  );
}

function warningLabel(code: string): string {
  if (code === "SOURCE_UNREACHABLE") return "旧链接不可达";
  if (code === "SOURCE_UNRESOLVED") return "旧链接无法解析";
  return code;
}

function onCheckboxChange(item: PrecheckItem, event: Event) {
  if (item.result !== "COMPATIBLE") return;
  const checked = (event.target as HTMLInputElement).checked;
  const next = new Set(acceptedSet.value);
  if (checked) {
    next.add(item.attachmentName);
  } else {
    next.delete(item.attachmentName);
  }
  emit("update:accepted-names", [...next]);
}

function selectAllCompatible() {
  emit(
    "update:accepted-names",
    compatibleItems.value.map((item) => item.attachmentName)
  );
}

function clearAccepted() {
  emit("update:accepted-names", []);
}
</script>

<template>
  <div class="flex flex-col gap-4">
    <LoadingState v-if="loading" :label="loadingLabel || '正在校验目标策略兼容性…'" />

    <ErrorState
      v-else-if="error"
      title="兼容性预检失败"
      :message="error.message"
      @retry="emit('retry')"
    >
      <div v-if="conflictLines.length > 0" class="flex flex-col gap-1 text-left">
        <span class="text-xs text-foreground-secondary">以下旧链接映射到多个新链接，请调整所选附件后重试：</span>
        <span v-for="line in conflictLines" :key="line" class="sm-code">{{ line }}</span>
      </div>
    </ErrorState>

    <template v-else-if="result">
      <section class="sm-panel sm-panel--plain" aria-label="兼容性预检汇总">
        <div class="flex flex-wrap items-start justify-between gap-2">
          <div class="min-w-0">
            <h3 class="sm-panel-title">
              目标策略兼容性预检
            </h3>
            <p class="sm-panel-desc">
              目标策略：{{ result.targetPolicy.displayName }}（{{ result.targetPolicy.name }}） ·
              校验器 {{ validatorSourceLabel(result.targetPolicy.validatorSource) }} · 检查时间
              {{ formatDateTime(result.checkedAt) }}
            </p>
          </div>
          <div class="sm-chip-row" data-testid="precheck-summary">
            <span class="sm-chip">已选附件 {{ selectedCount }}</span>
            <span class="sm-chip text-success">可转存 {{ compatibleCount }}</span>
            <span class="sm-chip text-danger">不可兼容 {{ incompatibleCount }}</span>
          </div>
        </div>
        <div class="sm-chip-row mt-3">
          <span
            v-for="text in describePolicyConstraints(result.targetPolicy)"
            :key="text"
            class="sm-chip"
          >
            {{ text }}
          </span>
        </div>

        <div
          v-if="!result.targetPolicy.configMapName"
          class="sm-notice sm-notice--danger mt-3"
          role="alert"
        >
          <span class="sm-notice-dot" aria-hidden="true"></span>
          <span>目标策略未引用 ConfigMap，Halo 无法解析上传配置，所有附件将被判定为不可兼容。</span>
        </div>
      </section>

      <section
        v-if="warningsTotal > 0"
        class="sm-notice sm-notice--warning"
        role="status"
        data-testid="source-warnings"
      >
        <span class="sm-notice-dot" aria-hidden="true"></span>
        <div class="flex min-w-0 flex-1 flex-col gap-1">
          <span class="font-medium text-foreground">源附件链接警告（仅提示，不阻止创建任务）</span>
          <ul class="m-0 flex list-none flex-col gap-1 p-0">
            <li
              v-for="(warning, index) in pagedWarnings"
              :key="`${warning.attachmentName}-${warning.code}-${index}`"
            >
              <span class="sm-code">{{ warning.code }}</span>
              {{ warningLabel(warning.code) }}：{{ displayNameFor(warning.attachmentName) }} —
              {{ warning.message }}
            </li>
          </ul>
          <div
            v-if="warningsTotal > 0"
            class="mt-1 flex justify-end"
            data-testid="source-warnings-pagination"
          >
            <VPagination
              :page="warningsPage"
              :size="warningsSize"
              :total="warningsTotal"
              :size-options="warningsSizeOptions"
              @change="onWarningsPageChange"
            />
          </div>
        </div>
      </section>

      <section class="sm-panel sm-panel--plain" aria-label="逐项兼容性结果">
        <div class="sm-wizard-toolbar">
          <div>
            <h3 class="sm-panel-title">逐项兼容性结果</h3>
            <p class="sm-panel-desc">
              「不可兼容」的附件不可勾选、不会提交；「全选可转存项」只会选中可转存项。仅勾选的可转存附件会进入下一阶段影响面预检与任务提交。
            </p>
          </div>
          <div class="flex flex-wrap items-center gap-2">
            <span class="text-xs text-foreground-secondary" data-testid="accepted-count">
              已选可转存项
              <strong class="text-foreground">{{ acceptedNames.length }}</strong>
              / {{ compatibleCount }}
            </span>
            <VButton
              size="sm"
              variant="outline"
              :disabled="compatibleCount === 0 || allCompatibleSelected"
              data-testid="select-all-compatible"
              @click="selectAllCompatible"
            >
              全选可转存项
            </VButton>
            <VButton
              v-if="acceptedNames.length > 0"
              size="sm"
              variant="ghost"
              @click="clearAccepted"
            >
              清空选择
            </VButton>
          </div>
        </div>

        <div
          v-if="compatibleCount === 0"
          class="sm-notice sm-notice--danger mt-3"
          role="alert"
          data-testid="no-compatible-notice"
        >
          <span class="sm-notice-dot" aria-hidden="true"></span>
          <span>
            所选附件均不兼容目标策略，无法继续。请返回上一步调整所选附件或更换目标策略。
          </span>
        </div>

        <ul class="sm-list mt-3" data-testid="precheck-list">
          <li
            v-for="item in pagedItems"
            :key="item.attachmentName"
            class="sm-list-item"
            :class="{
              'sm-list-item--selected':
                item.result === 'COMPATIBLE' && acceptedSet.has(item.attachmentName),
            }"
            :data-attachment-name="item.attachmentName"
            data-testid="precheck-row"
          >
            <input
              type="checkbox"
              class="mt-1.5 h-4 w-4 shrink-0"
              :checked="item.result === 'COMPATIBLE' && acceptedSet.has(item.attachmentName)"
              :disabled="item.result === 'INCOMPATIBLE'"
              :aria-label="`选择可转存附件 ${item.displayName || item.attachmentName}`"
              :data-testid="`precheck-checkbox-${item.attachmentName}`"
              @change="onCheckboxChange(item, $event)"
            />
            <div class="flex min-w-0 flex-1 flex-col gap-1">
              <div class="flex flex-wrap items-center gap-2">
                <span class="font-medium text-foreground">
                  {{ item.displayName || item.attachmentName }}
                </span>
                <span class="sm-mono text-foreground-muted">{{ item.attachmentName }}</span>
                <VTag
                  :color="item.result === 'COMPATIBLE' ? 'success' : 'danger'"
                  variant="soft"
                  size="sm"
                >
                  {{ item.result === "COMPATIBLE" ? "可转存" : "不可兼容" }}
                </VTag>
              </div>
              <ul
                v-if="item.reasons && item.reasons.length > 0"
                class="m-0 flex list-none flex-col gap-1 p-0 text-xs text-danger"
                data-testid="precheck-reasons"
              >
                <li v-for="reason in item.reasons" :key="`${reason.code}-${reason.message}`">
                  <span class="sm-code">{{ reason.code }}</span>
                  {{ reason.message }}
                </li>
              </ul>
              <ul
                v-if="warningsFor(item.attachmentName).length > 0"
                class="m-0 flex list-none flex-col gap-1 p-0 text-xs text-foreground-secondary"
              >
                <li
                  v-for="(warning, index) in warningsFor(item.attachmentName)"
                  :key="`${warning.code}-${index}`"
                >
                  <span class="sm-code">{{ warning.code }}</span>
                  {{ warning.message }}
                </li>
              </ul>
            </div>
          </li>
        </ul>

        <div
          v-if="total > 0"
          class="mt-3 flex justify-end border-t border-border pt-3"
          data-testid="precheck-pagination"
        >
          <VPagination
            :page="page"
            :size="size"
            :total="total"
            :size-options="sizeOptions"
            @change="onPageChange"
          />
        </div>
      </section>
    </template>

    <EmptyState
      v-else
      title="尚无兼容性预检结果"
      message="请返回上一步确认源策略、附件与目标策略后继续。"
    />
  </div>
</template>
