<script setup lang="ts">
import { VButton, VTag, VPagination } from "@halo-dev/components";
import { computed, ref, watch } from "vue";
import type { MigrationApiError } from "@/api/errors";
import type { PreviewField, PreviewRecord, PreviewResponse } from "@/api/types";
import EmptyState from "@/components/common/EmptyState.vue";
import ErrorState from "@/components/common/ErrorState.vue";
import LoadingState from "@/components/common/LoadingState.vue";
import SmSelect, { type SmSelectOption } from "@/components/common/SmSelect.vue";
import {
  formatDateTime,
  formatInteger,
  formatModelRef,
  modelKey,
} from "@/utils/format";
import { useClientPagination } from "@/utils/pagination";
import type { SubmitErrorView } from "@/utils/wizard";

interface RecordGroup {
  key: string;
  label: string;
  records: PreviewRecord[];
}

interface ModelOption {
  key: string;
  label: string;
  count: number;
}

const props = defineProps<{
  loading: boolean;
  error: MigrationApiError | null;
  result: PreviewResponse | null;
  submitError: SubmitErrorView | null;
  loadingLabel?: string;
}>();

const emit = defineEmits<{
  (e: "retry"): void;
}>();

const modelFilter = ref("");
const fieldFilter = ref("");

watch(
  () => props.result,
  () => {
    modelFilter.value = "";
    fieldFilter.value = "";
  }
);

const records = computed<PreviewRecord[]>(() => props.result?.records ?? []);

const fieldNeedle = computed(() => fieldFilter.value.trim().toLowerCase());

const hasActiveFilters = computed(() => !!modelFilter.value || fieldNeedle.value.length > 0);

const modelOptions = computed<ModelOption[]>(() => {
  const map = new Map<string, ModelOption>();
  for (const record of records.value) {
    const key = modelKey(record);
    const existing = map.get(key);
    if (existing) {
      existing.count += 1;
    } else {
      map.set(key, { key, label: formatModelRef(record), count: 1 });
    }
  }
  return [...map.values()];
});

const modelFilterOptions = computed<SmSelectOption[]>(() => [
  { value: "", label: "全部模型" },
  ...modelOptions.value.map((option) => ({
    value: option.key,
    label: `${option.label}（${option.count}）`,
  })),
]);

const filteredRecords = computed<PreviewRecord[]>(() =>
  records.value.filter((record) => {
    if (modelFilter.value && modelKey(record) !== modelFilter.value) {
      return false;
    }
    if (fieldNeedle.value) {
      const fields = record.fields ?? [];
      if (!fields.some((field) => field.path.toLowerCase().includes(fieldNeedle.value))) {
        return false;
      }
    }
    return true;
  })
);

const {
  page: recordsPage,
  size: recordsSize,
  sizeOptions: recordsSizeOptions,
  total: recordsTotal,
  pagedItems: pagedRecords,
  onPageChange: onRecordsPageChange,
  reset: resetRecordsPage,
} = useClientPagination(filteredRecords, 10);

watch(
  [() => props.result, modelFilter, fieldNeedle],
  () => resetRecordsPage()
);

const groupedRecords = computed<RecordGroup[]>(() => {
  const map = new Map<string, RecordGroup>();
  for (const record of pagedRecords.value) {
    const key = modelKey(record);
    let group = map.get(key);
    if (!group) {
      group = { key, label: formatModelRef(record), records: [] };
      map.set(key, group);
    }
    group.records.push(record);
  }
  return [...map.values()];
});

const attachments = computed(() => props.result?.attachments ?? []);
const {
  page: attachmentsPage,
  size: attachmentsSize,
  sizeOptions: attachmentsSizeOptions,
  total: attachmentsTotal,
  pagedItems: pagedAttachments,
  onPageChange: onAttachmentsPageChange,
  reset: resetAttachmentsPage,
} = useClientPagination(attachments, 10);

const scanErrors = computed(() => props.result?.scanErrors ?? []);
const {
  page: scanErrorsPage,
  size: scanErrorsSize,
  sizeOptions: scanErrorsSizeOptions,
  total: scanErrorsTotal,
  pagedItems: pagedScanErrors,
  onPageChange: onScanErrorsPageChange,
  reset: resetScanErrorsPage,
} = useClientPagination(scanErrors, 10);

watch(
  () => props.result,
  () => {
    resetAttachmentsPage();
    resetScanErrorsPage();
  }
);

const scanScopeText =
  "如果转存完成后选择改写链接引用，改写与影响面统计将覆盖全部通过 Halo 公开 API 可读取且未被排除的扩展记录：包括已注册核心模型与第三方插件模型，不按发布状态、回收站/逻辑删除、历史快照或草稿过滤（如 Post、SinglePage、Snapshot、Comment、Menu、ConfigMap、主题与插件设置等）。排除 Attachment（storage.halo.run/v1alpha1）、Secret（core v1alpha1）与本插件自有数据（storage-migrator.litx.cn 组下扩展及 ConfigMap storage-migrator-config）。未注册的孤儿扩展、磁盘上的主题模板文件、外站引用与外部搜索索引不在扫描范围内。改写只原位更新现有记录的命中字段，不新建快照，不改动版本指针、发布状态、页面地址与发布时间。";

function clearFilters() {
  modelFilter.value = "";
  fieldFilter.value = "";
}

function visibleFields(record: PreviewRecord): PreviewField[] {
  const fields = record.fields ?? [];
  if (!fieldNeedle.value) return fields;
  return fields.filter((field) => field.path.toLowerCase().includes(fieldNeedle.value));
}

function attachmentNameLabel(attachmentName: string): string {
  const impact = (props.result?.attachments ?? []).find(
    (item) => item.attachmentName === attachmentName
  );
  return impact?.displayName || attachmentName;
}

function safeLink(permalink?: string | null): string | undefined {
  if (!permalink) return undefined;
  const value = permalink.trim();
  if (!value) return undefined;
  if (/^https?:\/\/[^\s]+$/i.test(value)) {
    return value;
  }
  if (/^\/(?!\/)[^\s]*$/.test(value)) {
    return value;
  }
  return undefined;
}
</script>

<template>
  <div class="flex flex-col gap-4">
    <LoadingState v-if="loading" :label="loadingLabel || '正在计算影响面…'" />

    <ErrorState
      v-else-if="error"
      title="影响面预检失败"
      :message="error.message"
      @retry="emit('retry')"
    />

    <template v-else-if="result">
      <section class="sm-panel sm-panel--plain" aria-label="影响面汇总">
        <div class="sm-wizard-toolbar">
          <div class="min-w-0">
            <h3 class="sm-panel-title">
              影响面预检结果（若转存后选择改写）
            </h3>
            <p class="sm-panel-desc">
              统计时间 {{ formatDateTime(result.computedAt) }} · 结果仅代表当前时刻内容状态，是否改写将在附件转存完成后选择；如选择改写，改写阶段会按最新内容重新扫描。
            </p>
          </div>
          <div class="sm-chip-row" data-testid="preview-summary">
            <span class="sm-chip">
              受影响记录
              {{ formatInteger(result.summary?.affectedRecordCount ?? 0) }}
            </span>
            <span
              v-if="
                result.summary?.estimatedReplacements !== undefined &&
                result.summary?.estimatedReplacements !== null
              "
              class="sm-chip"
            >
              预计替换 {{ formatInteger(result.summary.estimatedReplacements) }} 次
            </span>
            <span class="sm-chip">
              涉及模型 {{ result.summary?.affectedModels?.length || 0 }}
            </span>
          </div>
        </div>

        <div
          v-if="(result.summary?.affectedModels || []).length > 0"
          class="sm-chip-row mt-3"
          data-testid="affected-models"
        >
          <span
            v-for="model in result.summary.affectedModels"
            :key="modelKey(model)"
            class="sm-chip"
          >
            {{ formatModelRef(model) }} · {{ model.recordCount }}
          </span>
        </div>

      </section>

      <section
        v-if="scanErrors.length > 0"
        class="sm-notice sm-notice--warning"
        role="status"
        data-testid="scan-errors"
      >
        <span class="sm-notice-dot" aria-hidden="true"></span>
        <div class="flex min-w-0 flex-1 flex-col gap-1">
          <span class="font-medium text-foreground">
            扫描过程中以下记录读取失败（未计入影响面统计）
          </span>
          <ul class="m-0 flex list-none flex-col gap-1 p-0">
            <li
              v-for="scanError in pagedScanErrors"
              :key="`${modelKey(scanError)}-${scanError.name}`"
            >
              <span class="sm-code">{{ formatModelRef(scanError) }}</span>
              {{ scanError.name }} — {{ scanError.message }}
            </li>
          </ul>
          <div
            v-if="scanErrorsTotal > 0"
            class="mt-1 flex justify-end"
            data-testid="scan-errors-pagination"
          >
            <VPagination
              :page="scanErrorsPage"
              :size="scanErrorsSize"
              :total="scanErrorsTotal"
              :size-options="scanErrorsSizeOptions"
              @change="onScanErrorsPageChange"
            />
          </div>
        </div>
      </section>

      <section class="sm-panel sm-panel--plain" aria-label="受影响记录">
        <div class="sm-wizard-toolbar">
          <div class="min-w-0">
            <h3 class="sm-panel-title">受影响记录</h3>
            <p class="sm-panel-desc">
              按模型分组展示命中记录的字段路径（JSON Pointer）与预计替换次数，支持按模型与字段路径筛选。
            </p>
          </div>
          <div class="flex flex-wrap items-end gap-2">
            <div v-if="modelOptions.length > 0" class="sm-field w-56">
              <label class="sm-label" for="sm-preview-model-filter">按模型筛选</label>
              <SmSelect
                id="sm-preview-model-filter"
                v-model="modelFilter"
                :options="modelFilterOptions"
                test-id="preview-model-filter"
                placeholder="全部模型"
              />
            </div>
            <div v-if="records.length > 0" class="sm-field w-56">
              <label class="sm-label" for="sm-preview-field-filter">按字段路径筛选</label>
              <input
                id="sm-preview-field-filter"
                v-model="fieldFilter"
                class="sm-input"
                placeholder="如 /spec/cover"
                data-testid="preview-field-filter"
              />
            </div>
            <VButton
              v-if="hasActiveFilters"
              size="sm"
              variant="ghost"
              data-testid="preview-clear-filters"
              @click="clearFilters"
            >
              清空筛选
            </VButton>
          </div>
        </div>

        <p v-if="hasActiveFilters" class="sm-help mt-2" data-testid="preview-filter-count">
          筛选后 {{ filteredRecords.length }} / {{ records.length }} 条记录
        </p>

        <EmptyState
          v-if="records.length === 0"
          title="未发现受影响的记录"
          message="没有公开 API 可读的非排除记录引用所选附件的旧链接。"
        />

        <EmptyState
          v-else-if="filteredRecords.length === 0"
          title="没有符合筛选条件的记录"
          message="请调整模型或字段路径筛选条件。"
          :show-image="false"
        >
          <VButton size="sm" @click="clearFilters">清空筛选</VButton>
        </EmptyState>

        <div v-else class="mt-3 flex flex-col gap-4" data-testid="preview-groups">
          <div
            v-for="group in groupedRecords"
            :key="group.key"
            :data-model="group.key"
            data-testid="preview-group"
          >
            <div class="flex flex-wrap items-center gap-2">
              <span class="sm-mono font-medium text-foreground">{{ group.label }}</span>
              <VTag color="neutral" variant="soft" size="sm">
                {{ group.records.length }} 条记录
              </VTag>
            </div>
            <ul class="sm-list mt-2">
              <li
                v-for="record in group.records"
                :key="record.name"
                class="sm-list-item"
                :data-record-name="record.name"
                data-testid="preview-record"
              >
                <div class="flex min-w-0 flex-1 flex-col gap-1">
                  <div class="flex flex-wrap items-center gap-2">
                    <span class="font-medium text-foreground">
                      {{ record.displayLabel || record.name }}
                    </span>
                    <span class="sm-mono text-foreground-muted">{{ record.name }}</span>
                    <a
                      v-if="safeLink(record.permalink)"
                      :href="safeLink(record.permalink)"
                      class="text-xs text-link hover:underline"
                      target="_blank"
                      rel="noopener noreferrer"
                    >
                      {{ record.permalink }}
                    </a>
                    <span v-else-if="record.permalink" class="text-xs text-foreground-muted">
                      {{ record.permalink }}
                    </span>
                  </div>

                  <ul
                    v-if="visibleFields(record).length > 0"
                    class="m-0 flex list-none flex-col gap-1 p-0"
                    data-testid="preview-fields"
                  >
                    <li
                      v-for="field in visibleFields(record)"
                      :key="field.path"
                      class="flex flex-wrap items-center gap-2 text-xs text-foreground-secondary"
                    >
                      <span class="sm-code">{{ field.path }}</span>
                      <span>预计替换 {{ field.estimatedReplacements }} 次</span>
                      <VTag
                        v-for="attachmentName in field.attachmentNames || []"
                        :key="attachmentName"
                        color="neutral"
                        variant="soft"
                        size="sm"
                      >
                        {{ attachmentNameLabel(attachmentName) }}
                      </VTag>
                    </li>
                  </ul>
                </div>
              </li>
            </ul>
          </div>
        </div>

        <div
          v-if="recordsTotal > 0"
          class="mt-3 flex justify-end border-t border-border pt-3"
          data-testid="preview-pagination"
        >
          <VPagination
            :page="recordsPage"
            :size="recordsSize"
            :total="recordsTotal"
            :size-options="recordsSizeOptions"
            @change="onRecordsPageChange"
          />
        </div>
      </section>

      <section class="sm-panel sm-panel--plain" aria-label="所选附件引用情况">
        <h3 class="sm-panel-title">所选附件的引用情况</h3>
        <div
          v-if="(result.attachments || []).length === 0"
          class="mt-2 text-xs text-foreground-muted"
        >
          暂无附件影响数据。
        </div>
        <div v-else class="sm-table-wrap mt-3">
          <table class="sm-table">
            <thead>
              <tr>
                <th>附件</th>
                <th>被引用记录数</th>
                <th>引用模型分布</th>
                <th>状态</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="impact in pagedAttachments"
                :key="impact.attachmentName"
                :data-attachment-name="impact.attachmentName"
                data-testid="preview-attachment"
              >
                <td>
                  <div class="font-medium text-foreground">
                    {{ impact.displayName || impact.attachmentName }}
                  </div>
                  <div class="sm-mono text-foreground-muted">{{ impact.attachmentName }}</div>
                </td>
                <td>{{ impact.referencedRecordCount }}</td>
                <td>
                  <div v-if="(impact.byModel || []).length > 0" class="sm-chip-row">
                    <span
                      v-for="model in impact.byModel"
                      :key="modelKey(model)"
                      class="sm-chip"
                    >
                      {{ model.kind }} {{ model.recordCount }}
                    </span>
                  </div>
                  <span v-else class="text-foreground-muted">—</span>
                </td>
                <td>
                  <VTag v-if="impact.noReference" color="success" variant="soft" size="sm">
                    未被引用
                  </VTag>
                  <VTag v-else color="warning" variant="soft" size="sm">仍被引用</VTag>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div
          v-if="attachmentsTotal > 0"
          class="mt-3 flex justify-end border-t border-border pt-3"
          data-testid="preview-attachments-pagination"
        >
          <VPagination
            :page="attachmentsPage"
            :size="attachmentsSize"
            :total="attachmentsTotal"
            :size-options="attachmentsSizeOptions"
            @change="onAttachmentsPageChange"
          />
        </div>
      </section>

      <section class="sm-panel" data-testid="scan-scope">
        <h3 class="sm-panel-title">扫描范围说明</h3>
        <p class="sm-panel-desc">{{ scanScopeText }}</p>
      </section>

      <section
        v-if="submitError"
        class="sm-notice sm-notice--danger"
        role="alert"
        data-testid="submit-error"
      >
        <span class="sm-notice-dot" aria-hidden="true"></span>
        <div class="flex min-w-0 flex-1 flex-col gap-1">
          <span class="font-medium text-foreground">{{ submitError.title }}</span>
          <span>{{ submitError.message }}</span>
          <ul v-if="submitError.items.length > 0" class="m-0 flex list-none flex-col gap-1 p-0">
            <li v-for="(line, index) in submitError.items" :key="`${index}-${line}`">
              {{ line }}
            </li>
          </ul>
        </div>
      </section>
    </template>

    <EmptyState
      v-else
      title="尚未计算影响面"
      message="请返回上一步完成兼容性预检，或点击「重新计算影响面」重试。"
    />
  </div>
</template>
