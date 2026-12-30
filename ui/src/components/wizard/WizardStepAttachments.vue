<script setup lang="ts">
import { VButton, VPagination, VTag } from "@halo-dev/components";
import { computed, ref, watch } from "vue";
import RiFileTransferLine from "~icons/ri/file-transfer-line";
import RiSearchLine from "~icons/ri/search-line";
import type {
  AttachmentGroupSummary,
  AttachmentSummary,
  PolicySummary,
} from "@/api/types";
import type { MigrationApiError } from "@/api/errors";
import EmptyState from "@/components/common/EmptyState.vue";
import ErrorState from "@/components/common/ErrorState.vue";
import LoadingState from "@/components/common/LoadingState.vue";
import SmSelect, { type SmSelectOption } from "@/components/common/SmSelect.vue";
import AttachmentDetailModal from "@/components/wizard/AttachmentDetailModal.vue";
import { attachmentStatusMeta } from "@/utils/attachmentStatus";
import { formatBytes, formatDateTime, formatModelCounts } from "@/utils/format";
import { describePolicyConstraints, validatorSourceLabel } from "@/utils/policy";

const UNGROUPED_GROUP = "__ungrouped__";
const ATTACHMENT_PAGE_SIZE_OPTIONS = [10, 20, 50, 100, 200];

const MEDIA_TYPE_OPTIONS = [
  { value: "", label: "全部类型" },
  { value: "image", label: "图片" },
  { value: "video", label: "视频" },
  { value: "audio", label: "音频" },
  { value: "file", label: "文件" },
];

const props = defineProps<{
  policies: PolicySummary[];
  policiesLoading: boolean;
  policiesError: MigrationApiError | null;
  sourcePolicyName: string;
  attachments: AttachmentSummary[];
  total: number;
  page: number;
  size: number;
  loading: boolean;
  loaded: boolean;
  referenceStatsLoading?: boolean;
  referenceStatsError?: boolean;
  referenceStatsAttempted?: string[];
  referenceStatsTotal?: number | null;
  error: MigrationApiError | null;
  keyword: string;
  mediaType: string;
  groupName: string;
  groups: AttachmentGroupSummary[];
  selectedNames: string[];
  selectedTotalSize: number;
  selectingAll?: boolean;
}>();

const emit = defineEmits<{
  (e: "update:source-policy-name", value: string): void;
  (e: "update:selected-names", value: string[]): void;
  (e: "select-all-policy"): void;
  (e: "stats"): void;
  (
    e: "search",
    payload: { keyword: string; mediaType: string; groupName: string }
  ): void;
  (e: "page-change", payload: { page: number; size: number }): void;
  (e: "retry-policies"): void;
  (e: "retry-attachments"): void;
}>();

const keywordDraft = ref(props.keyword);
const mediaTypeDraft = ref(props.mediaType);
const groupNameDraft = ref(props.groupName);

watch(
  () => props.keyword,
  (value) => {
    keywordDraft.value = value;
  }
);
watch(
  () => props.mediaType,
  (value) => {
    mediaTypeDraft.value = value;
  }
);
watch(
  () => props.groupName,
  (value) => {
    groupNameDraft.value = value;
  }
);
const selectedSet = computed(() => new Set(props.selectedNames));

const selectedSourcePolicy = computed(() =>
  props.policies.find((policy) => policy.name === props.sourcePolicyName)
);

const hasFilters = computed(
  () => !!(props.keyword || props.mediaType || props.groupName)
);

const sourcePolicyOptions = computed<SmSelectOption[]>(() => [
  { value: "", label: "请选择源存储策略" },
  ...props.policies.map((policy) => ({
    value: policy.name,
    label: `${policy.displayName}（${policy.name} · ${policy.templateName}）`,
  })),
]);

const groupOptions = computed<SmSelectOption[]>(() => [
  { value: "", label: "全部分组" },
  { value: UNGROUPED_GROUP, label: "未分组" },
  ...props.groups.map((group) => ({
    value: group.name,
    label: group.displayName || group.name,
  })),
]);

const allPageSelected = computed(
  () =>
    props.attachments.length > 0 &&
    props.attachments.every((attachment) => selectedSet.value.has(attachment.name))
);

function onSourceChange(value: string) {
  emit("update:source-policy-name", value);
}

function submitSearch() {
  emit("search", {
    keyword: keywordDraft.value.trim(),
    mediaType: mediaTypeDraft.value,
    groupName: groupNameDraft.value,
  });
}

function onMediaTypeChange() {
  emit("search", {
    keyword: keywordDraft.value.trim(),
    mediaType: mediaTypeDraft.value,
    groupName: groupNameDraft.value,
  });
}

function onGroupChange() {
  emit("search", {
    keyword: keywordDraft.value.trim(),
    mediaType: mediaTypeDraft.value,
    groupName: groupNameDraft.value,
  });
}

function resetFilters() {
  keywordDraft.value = "";
  mediaTypeDraft.value = "";
  groupNameDraft.value = "";
  emit("search", {
    keyword: "",
    mediaType: "",
    groupName: "",
  });
}

function updateSelection(next: Set<string>) {
  emit("update:selected-names", [...next]);
}

function onCheckboxChange(name: string, event: Event) {
  const checked = (event.target as HTMLInputElement).checked;
  const next = new Set(selectedSet.value);
  if (checked) {
    next.add(name);
  } else {
    next.delete(name);
  }
  updateSelection(next);
}

function toggleAllPage(event: Event) {
  const checked = (event.target as HTMLInputElement).checked;
  const next = new Set(selectedSet.value);
  for (const attachment of props.attachments) {
    if (checked) {
      next.add(attachment.name);
    } else {
      next.delete(attachment.name);
    }
  }
  updateSelection(next);
}

function clearSelection() {
  emit("update:selected-names", []);
}

function onPageChange(value: { page: number; size: number }) {
  emit("page-change", value);
}

const detailItem = ref<AttachmentSummary | null>(null);

function openDetail(item: AttachmentSummary) {
  detailItem.value = item;
}

function closeDetail() {
  detailItem.value = null;
}

function policyDisplayName(item: AttachmentSummary): string | undefined {
  return props.policies.find((policy) => policy.name === item.policyName)?.displayName;
}

function groupDisplayName(item: AttachmentSummary): string {
  if (!item.groupName) {
    return "未分组";
  }
  return (
    props.groups.find((group) => group.name === item.groupName)?.displayName ||
    item.groupName
  );
}

function thumbUrl(item: AttachmentSummary): string {
  return (
    item.thumbnails?.S ||
    item.thumbnails?.L ||
    item.thumbnails?.M ||
    item.thumbnails?.XL ||
    ""
  );
}

function referenceCount(item: AttachmentSummary): number {
  return item.referenceStats?.referencedRecordCount ?? 0;
}

function byModelText(item: AttachmentSummary): string {
  return formatModelCounts(item.referenceStats?.byModel);
}
</script>

<template>
  <div class="flex flex-col gap-4">
    <section class="sm-panel sm-panel--plain" aria-label="源存储策略">
      <h3 class="sm-panel-title">选择源存储策略</h3>
      <p class="sm-panel-desc">
        从源存储策略中勾选需要转存的旧附件；处于删除中（Terminating）的附件不会出现在列表中。
      </p>

      <LoadingState
        v-if="policiesLoading && policies.length === 0"
        compact
        label="正在加载存储策略…"
      />
      <ErrorState
        v-else-if="policiesError && policies.length === 0"
        title="存储策略加载失败"
        :message="policiesError.message"
        @retry="emit('retry-policies')"
      />
      <EmptyState
        v-else-if="policies.length === 0"
        title="暂无可用存储策略"
        message="请先在 Halo 后台配置存储策略，然后刷新页面。"
      >
        <VButton size="sm" @click="emit('retry-policies')">刷新</VButton>
      </EmptyState>
      <template v-else>
        <div class="mt-3 sm-policy-picker">
          <div class="sm-field">
            <label class="sm-label" for="sm-source-policy">源存储策略</label>
            <SmSelect
              id="sm-source-policy"
              :model-value="sourcePolicyName"
              :options="sourcePolicyOptions"
              test-id="source-policy-select"
              placeholder="请选择源存储策略"
              muted-empty
              @update:model-value="onSourceChange"
            />
          </div>
          <div class="sm-policy-picker-aside">
            <div
              v-if="selectedSourcePolicy"
              class="sm-chip-row"
              data-testid="source-policy-summary"
            >
              <span class="sm-chip sm-chip--primary">
                模板 {{ selectedSourcePolicy.templateName }}
              </span>
              <span class="sm-chip">
                校验器 {{ validatorSourceLabel(selectedSourcePolicy.validatorSource) }}
              </span>
              <span v-if="selectedSourcePolicy.configMapName" class="sm-chip">
                配置 {{ selectedSourcePolicy.configMapName }}
              </span>
              <span
                v-for="text in describePolicyConstraints(selectedSourcePolicy)"
                :key="text"
                class="sm-chip"
              >
                {{ text }}
              </span>
            </div>
            <p v-else class="sm-help">
              选择源存储策略后，这里会显示该策略的模板、校验器与限制，并在下方列出可转存的附件。
            </p>
          </div>
        </div>
      </template>
    </section>

    <section v-if="sourcePolicyName" class="sm-panel sm-panel--plain" aria-label="选择附件">
      <div class="sm-wizard-toolbar">
        <div>
          <h3 class="sm-panel-title">勾选要转存的旧附件</h3>
          <p class="sm-panel-desc">
            支持按关键字、媒体类型与附件分组筛选；点击附件可查看详情，选择会跨页保留，可随时清空重选。
          </p>
        </div>
        <div class="flex flex-wrap items-center gap-2">
          <span class="text-xs text-foreground-secondary" data-testid="selected-count">
            已选 <strong class="text-foreground">{{ selectedNames.length }}</strong> 个附件
            <template v-if="selectedNames.length > 0">
              · 合计
              <strong class="text-foreground" data-testid="selected-total-size">
                {{ formatBytes(selectedTotalSize) }}
              </strong>
            </template>
          </span>
          <VButton
            v-if="selectedNames.length > 0"
            size="sm"
            :loading="props.referenceStatsLoading"
            :disabled="props.referenceStatsLoading"
            data-testid="reference-stats"
            @click="emit('stats')"
          >
            统计引用
          </VButton>
          <span
            v-if="!props.referenceStatsLoading && props.referenceStatsTotal != null"
            class="text-xs text-foreground-secondary"
            data-testid="reference-stats-total"
          >
            共统计到 <strong class="text-foreground">{{ props.referenceStatsTotal }}</strong> 条引用
          </span>
          <VButton
            v-if="selectedNames.length > 0"
            size="sm"
            variant="ghost"
            data-testid="clear-selection"
            @click="clearSelection"
          >
            清空选择
          </VButton>
        </div>
      </div>

      <form class="mt-3 flex flex-wrap items-end gap-2" @submit.prevent="submitSearch">
        <div class="sm-field min-w-48 flex-1">
          <label class="sm-label" for="sm-attachment-keyword">关键字</label>
          <input
            id="sm-attachment-keyword"
            v-model="keywordDraft"
            class="sm-input"
            type="search"
            placeholder="按显示名或附件名搜索"
            data-testid="attachment-keyword"
          />
        </div>
        <div class="sm-field sm-filter-field sm-filter-field--media">
          <label class="sm-label" for="sm-attachment-media-type">媒体类型</label>
          <SmSelect
            id="sm-attachment-media-type"
            v-model="mediaTypeDraft"
            :options="MEDIA_TYPE_OPTIONS"
            test-id="attachment-media-type"
            @change="onMediaTypeChange"
          />
        </div>
        <div class="sm-field sm-filter-field sm-filter-field--group">
          <label class="sm-label" for="sm-attachment-group">附件分组</label>
          <SmSelect
            id="sm-attachment-group"
            v-model="groupNameDraft"
            :options="groupOptions"
            test-id="attachment-group"
            @change="onGroupChange"
          />
        </div>
        <VButton size="sm" native-type="submit" data-testid="attachment-search">
          <template #icon>
            <RiSearchLine />
          </template>
          查询
        </VButton>
        <VButton v-if="hasFilters" size="sm" variant="ghost" @click="resetFilters">重置</VButton>
      </form>

      <LoadingState v-if="loading && !loaded" compact label="正在加载附件…" />

      <ErrorState
        v-else-if="error && !loaded"
        title="附件列表加载失败"
        :message="error.message"
        @retry="emit('retry-attachments')"
      />

      <EmptyState
        v-else-if="attachments.length === 0"
        title="没有符合条件的附件"
        :message="
          hasFilters
            ? '请调整关键字、媒体类型或附件分组筛选后重试。'
            : '该存储策略下暂无可转存的附件（处于删除中的附件不会显示）。'
        "
      >
        <VButton v-if="hasFilters" size="sm" @click="resetFilters">清空筛选</VButton>
      </EmptyState>

      <template v-else>
        <div
          v-if="error"
          class="sm-notice sm-notice--danger mt-3"
          role="alert"
        >
          <span class="sm-notice-dot" aria-hidden="true"></span>
          <div class="flex min-w-0 flex-1 flex-col gap-1">
            <span class="font-medium text-foreground">刷新附件列表失败</span>
            <span>{{ error.message }}</span>
          </div>
          <VButton size="sm" variant="outline" @click="emit('retry-attachments')">重试</VButton>
        </div>

        <div class="mt-3 flex flex-wrap items-center justify-between gap-2">
          <div class="flex flex-wrap items-center gap-3">
            <label class="sm-check">
              <input
                type="checkbox"
                :checked="allPageSelected"
                :disabled="loading"
                data-testid="select-all-page"
                @change="toggleAllPage"
              />
              <span>全选当前页</span>
            </label>
            <VButton
              size="sm"
              variant="outline"
              :disabled="loading || selectingAll || total === 0"
              :loading="selectingAll"
              data-testid="select-all-policy"
              @click="emit('select-all-policy')"
            >
              {{
                hasFilters
                  ? `选择筛选结果中的全部附件（${total}）`
                  : `选择该存储策略下的全部附件（${total}）`
              }}
            </VButton>
            <VButton
              size="sm"
              variant="ghost"
              :disabled="selectingAll || selectedNames.length === 0"
              data-testid="clear-all-selection"
              @click="clearSelection"
            >
              取消选择所有附件
            </VButton>
          </div>
          <span class="text-xs text-foreground-muted">共 {{ total }} 个附件</span>
        </div>

        <ul class="sm-list mt-2" data-testid="attachment-list">
          <li
            v-for="item in attachments"
            :key="item.name"
            class="sm-list-item"
            :class="{ 'sm-list-item--selected': selectedSet.has(item.name) }"
            :data-attachment-name="item.name"
            data-testid="attachment-row"
          >
            <input
              type="checkbox"
              class="mt-1.5 h-4 w-4 shrink-0"
              :checked="selectedSet.has(item.name)"
              :aria-label="`选择 ${item.displayName || item.name}`"
              :data-testid="`attachment-checkbox-${item.name}`"
              @change="onCheckboxChange(item.name, $event)"
            />
            <button
              type="button"
              class="sm-list-item-link"
              :title="`查看 ${item.displayName || item.name} 的详情`"
              :data-testid="`attachment-detail-link-${item.name}`"
              @click="openDetail(item)"
            >
              <img
                v-if="thumbUrl(item)"
                :src="thumbUrl(item)"
                class="sm-thumb"
                alt=""
                loading="lazy"
              />
              <div v-else class="sm-thumb flex items-center justify-center" aria-hidden="true">
                <RiFileTransferLine class="h-4 w-4 text-foreground-muted" />
              </div>
              <div class="flex min-w-0 flex-1 flex-col gap-1">
                <div class="flex flex-wrap items-center gap-2">
                  <span class="truncate font-medium text-foreground">
                    {{ item.displayName || item.name }}
                  </span>
                  <VTag
                    :color="attachmentStatusMeta(item.migrationStatus).color"
                    variant="soft"
                    size="sm"
                    data-testid="attachment-status-tag"
                  >
                    {{ attachmentStatusMeta(item.migrationStatus).label }}
                  </VTag>
                  <span v-if="item.mediaType" class="sm-chip">{{ item.mediaType }}</span>
                  <span class="sm-chip">{{ formatBytes(item.size) }}</span>
                  <VTag
                    v-if="item.migrationState?.latestJobName"
                    color="info"
                    variant="soft"
                    size="sm"
                  >
                    最近迁移 {{ item.migrationState.latestJobName }}
                  </VTag>
                </div>
                <div class="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-foreground-secondary">
                  <span class="sm-mono text-foreground-muted">{{ item.name }}</span>
                  <span
                    v-if="
                      props.referenceStatsLoading &&
                      props.referenceStatsAttempted?.includes(item.name) &&
                      !item.referenceStats
                    "
                  >
                    引用统计中…
                  </span>
                  <span
                    v-else-if="
                      props.referenceStatsError &&
                      props.referenceStatsAttempted?.includes(item.name) &&
                      !item.referenceStats
                    "
                    class="text-foreground-muted"
                  >
                    引用统计不可用
                  </span>
                  <span v-else-if="item.referenceStats">
                    引用 {{ referenceCount(item) }} 条记录<span v-if="byModelText(item)"
                      >（{{ byModelText(item) }}）</span
                    >
                  </span>
                  <span v-if="item.creationTimestamp">
                    创建于 {{ formatDateTime(item.creationTimestamp) }}
                  </span>
                </div>
                <div v-if="item.tags && item.tags.length > 0" class="sm-chip-row">
                  <VTag
                    v-for="tag in item.tags || []"
                    :key="tag"
                    color="neutral"
                    variant="soft"
                    size="sm"
                  >
                    {{ tag }}
                  </VTag>
                </div>
              </div>
            </button>
          </li>
        </ul>

        <div class="mt-3 flex justify-end">
          <VPagination
            :page="page"
            :size="size"
            :total="total"
            :size-options="ATTACHMENT_PAGE_SIZE_OPTIONS"
            @change="onPageChange"
          />
        </div>
      </template>
    </section>

    <AttachmentDetailModal
      v-if="detailItem"
      :item="detailItem"
      :policy-display-name="policyDisplayName(detailItem)"
      :group-display-name="groupDisplayName(detailItem)"
      @close="closeDetail"
    />
  </div>
</template>
