<script setup lang="ts">
import { VButton, VTag, VModal, VPagination } from "@halo-dev/components";
import { computed, reactive, ref, watch } from "vue";
import type { MigrationApiError } from "@/api/errors";
import type { ConflictAction, JobDetail, RewriteItemDetail } from "@/api/types";
import LoadingState from "@/components/common/LoadingState.vue";
import SmSelect, { type SmSelectOption } from "@/components/common/SmSelect.vue";
import RiArrowDownSLine from "~icons/ri/arrow-down-s-line";
import RiArrowUpSLine from "~icons/ri/arrow-up-s-line";
import {
  CONFLICT_ACTION_META,
  CONFLICT_REASON_LABEL,
  actionKey,
  editorUrl,
  rewriteItemCanExclude,
  rewriteItemCanRetry,
  rewriteItemCanRollback,
  rewriteItemHasConflict,
  rewriteStateMeta,
  safeLink,
  shortHash,
} from "@/utils/detail";
import { formatModelRef, modelKey } from "@/utils/format";
import { DEFAULT_PAGE_SIZE_OPTIONS } from "@/utils/pagination";

interface RewriteGroup {
  key: string;
  label: string;
  items: RewriteItemDetail[];
}

const STATE_FILTER_OPTIONS: SmSelectOption[] = [
  { value: "", label: "全部状态" },
  { value: "ROLLBACK_CONFLICT", label: "回滚冲突" },
  { value: "FAILED", label: "改写失败" },
  { value: "EXCLUDED", label: "已排除" },
  { value: "REWRITTEN", label: "已改写" },
];

const props = withDefaults(
  defineProps<{
    job: JobDetail;
    rewriteItems: RewriteItemDetail[];
    total: number;
    page: number;
    size: number;
    stateFilter: string;
    loading?: boolean;
    error?: MigrationApiError | null;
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
  (e: "retry", item: RewriteItemDetail): void;
  (e: "exclude", item: RewriteItemDetail): void;
  (e: "rollback-item", item: RewriteItemDetail): void;
  (e: "resolve-conflict", payload: { item: RewriteItemDetail; action: ConflictAction }): void;
  (e: "page-change", payload: { page: number; size: number }): void;
  (e: "update:state-filter", value: string): void;
  (e: "reload"): void;
  (e: "update:open", value: boolean): void;
}>();

const conflictActions = reactive<Record<string, ConflictAction | "">>({});
const rollbackTarget = ref<RewriteItemDetail | null>(null);

watch(
  () => props.rewriteItems,
  (items) => {
    // Keep selections for items on other pages; only drop entries whose item
    // is visible here and is no longer a rollback conflict.
    for (const item of items ?? []) {
      if (item.state !== "ROLLBACK_CONFLICT" && conflictActions[item.name]) {
        delete conflictActions[item.name];
      }
    }
  },
  { immediate: true }
);

watch(
  () => props.job.name,
  () => {
    for (const key of Object.keys(conflictActions)) {
      delete conflictActions[key];
    }
    rollbackTarget.value = null;
  }
);

watch(
  () => props.job.phase,
  () => {
    rollbackTarget.value = null;
  }
);

function requestRollback(item: RewriteItemDetail) {
  if (props.actionLoading) return;
  rollbackTarget.value = item;
}

function closeRollbackConfirm() {
  if (props.actionLoading) return;
  rollbackTarget.value = null;
}

function confirmRollback() {
  const item = rollbackTarget.value;
  if (!item || props.actionLoading) return;
  rollbackTarget.value = null;
  emit("rollback-item", item);
}

const rewriteItems = computed(() => props.rewriteItems ?? []);

const groups = computed<RewriteGroup[]>(() => {
  const map = new Map<string, RewriteGroup>();
  for (const item of rewriteItems.value) {
    const key = modelKey(item.record);
    let group = map.get(key);
    if (!group) {
      group = { key, label: formatModelRef(item.record), items: [] };
      map.set(key, group);
    }
    group.items.push(item);
  }
  return [...map.values()];
});

function isLoading(prefix: string, item: RewriteItemDetail): boolean {
  return props.actionLoading === actionKey(prefix, item.name);
}

function isConflictLoading(item: RewriteItemDetail): boolean {
  return isLoading("rewrite-resolve", item);
}

function conflictAction(item: RewriteItemDetail): ConflictAction | "" {
  return conflictActions[item.name] ?? "";
}

function setConflictAction(item: RewriteItemDetail, action: ConflictAction) {
  conflictActions[item.name] = action;
}

function canResolveConflict(item: RewriteItemDetail): boolean {
  return conflictAction(item) !== "" && !isConflictLoading(item) && !props.actionLoading;
}

function resolveConflict(item: RewriteItemDetail) {
  const action = conflictAction(item);
  if (!action) return;
  emit("resolve-conflict", { item, action });
}

function recordPermalink(item: RewriteItemDetail): string | undefined {
  return safeLink(item.permalink);
}

function recordEditorUrl(item: RewriteItemDetail): string | null {
  return editorUrl(item.record);
}

function displayName(item: RewriteItemDetail): string {
  return item.displayLabel || item.record.name;
}
</script>

<template>
  <section class="sm-detail-section" data-testid="rewrite-panel">
    <div class="sm-detail-section-head">
      <div class="min-w-0">
        <h3 class="sm-panel-title">改写项</h3>
        <p class="sm-panel-desc">
          按模型分组展示受影响记录、处理结果、命中字段路径与替换次数；不展示字段内容全文。
        </p>
      </div>
      <div class="flex flex-wrap items-center gap-2">
        <div class="sm-field w-36">
          <SmSelect
            id="sm-rewrite-state-filter"
            :model-value="stateFilter"
            :options="STATE_FILTER_OPTIONS"
            test-id="rewrite-state-filter"
            @update:model-value="emit('update:state-filter', $event)"
          />
        </div>
        <div class="sm-chip-row">
          <span class="sm-chip">改写项 {{ job.rewriteItemCount }}</span>
          <span class="sm-chip">成功 {{ job.rewrittenCount }}</span>
          <span class="sm-chip" :class="job.failedRewriteItemCount > 0 ? 'text-danger' : ''">
            失败 {{ job.failedRewriteItemCount }}
          </span>
          <span v-if="stateFilter" class="sm-chip">筛选后 {{ total }}</span>
        </div>
        <VButton
          size="sm"
          variant="outline"
          :aria-expanded="open"
          data-testid="rewrite-toggle"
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
    <LoadingState v-if="loading && rewriteItems.length === 0" compact label="正在加载改写项…" />

    <div
      v-else-if="error && rewriteItems.length === 0"
      class="sm-notice sm-notice--danger"
      role="alert"
      data-testid="rewrite-error"
    >
      <span class="sm-notice-dot" aria-hidden="true"></span>
      <div class="flex min-w-0 flex-1 flex-col gap-1">
        <span class="font-medium text-foreground">改写项加载失败</span>
        <span>{{ error.message }}</span>
      </div>
      <VButton size="sm" variant="outline" @click="emit('reload')">重试</VButton>
    </div>

    <div
      v-else-if="rewriteItems.length === 0"
      class="text-xs text-foreground-muted"
      data-testid="rewrite-empty"
    >
      {{
        stateFilter
          ? "当前筛选条件下没有改写项。"
          : job.phase === "REWRITING"
            ? "尚未生成改写项，正在扫描可改写记录。"
            : "暂无改写项。"
      }}
    </div>

    <div v-if="error && rewriteItems.length > 0" class="sm-notice sm-notice--danger" role="alert">
      <span class="sm-notice-dot" aria-hidden="true"></span>
      <div class="flex min-w-0 flex-1 flex-col gap-1">
        <span class="font-medium text-foreground">刷新改写项失败</span>
        <span>{{ error.message }}</span>
      </div>
      <VButton size="sm" variant="outline" @click="emit('reload')">重试</VButton>
    </div>

    <div v-if="rewriteItems.length > 0" class="flex flex-col gap-4" data-testid="rewrite-groups">
      <div
        v-for="group in groups"
        :key="group.key"
        :data-model="group.key"
        data-testid="rewrite-group"
      >
        <div class="flex flex-wrap items-center gap-2">
          <span class="sm-mono font-medium text-foreground">{{ group.label }}</span>
          <VTag color="neutral" variant="soft" size="sm">{{ group.items.length }} 条记录</VTag>
        </div>

        <ul class="sm-list mt-2">
          <li
            v-for="item in group.items"
            :key="item.name"
            class="sm-detail-item"
            :class="{
              'sm-detail-item--conflict': rewriteItemHasConflict(job, item),
              'sm-detail-item--danger': item.state === 'FAILED',
            }"
            :data-rewrite-item-name="item.name"
            :data-rewrite-state="item.state"
            data-testid="rewrite-item"
          >
            <div class="sm-detail-item-head">
              <span class="font-medium text-foreground">{{ displayName(item) }}</span>
              <span
                v-if="displayName(item) !== item.record.name"
                class="sm-mono text-foreground-muted"
              >
                {{ item.record.name }}
              </span>
              <VTag
                :color="rewriteStateMeta(item.state).color"
                variant="soft"
                size="sm"
                :data-testid="`rewrite-state-${item.name}`"
              >
                {{ rewriteStateMeta(item.state).label }}
              </VTag>
              <span v-if="item.replacedCount !== undefined" class="text-xs text-foreground-secondary">
                替换 {{ item.replacedCount }} 次
              </span>
            </div>

            <div class="sm-detail-meta">
              <a
                v-if="recordPermalink(item)"
                :href="recordPermalink(item)"
                class="text-link hover:underline"
                target="_blank"
                rel="noopener noreferrer"
                data-testid="rewrite-permalink"
              >
                {{ item.permalink }}
              </a>
              <span v-else-if="item.permalink" class="sm-mono">{{ item.permalink }}</span>
              <a
                v-if="recordEditorUrl(item)"
                :href="recordEditorUrl(item)!"
                class="text-link hover:underline"
                target="_blank"
                rel="noopener noreferrer"
                data-testid="rewrite-editor-link"
              >
                在编辑器中打开
              </a>
            </div>

            <div
              v-if="(item.affectedAttachmentNames || []).length > 0"
              class="sm-chip-row"
            >
              <span class="text-xs text-foreground-muted">命中附件：</span>
              <VTag
                v-for="attachmentName in item.affectedAttachmentNames"
                :key="attachmentName"
                color="neutral"
                variant="soft"
                size="sm"
              >
                {{ attachmentName }}
              </VTag>
            </div>

            <ul v-if="(item.fields || []).length > 0" class="sm-field-list" data-testid="rewrite-fields">
              <li v-for="field in item.fields" :key="field.path">
                <span class="sm-code">{{ field.path }}</span>
                <span>替换 {{ field.replacements ?? 0 }} 次</span>
                <VTag
                  v-for="attachmentName in field.attachmentNames || []"
                  :key="attachmentName"
                  color="neutral"
                  variant="soft"
                  size="sm"
                >
                  {{ attachmentName }}
                </VTag>
              </li>
            </ul>

            <div
              v-if="item.state === 'WRITING'"
              class="sm-notice"
              role="status"
              data-testid="rewrite-writing-hint"
            >
              <span class="sm-notice-dot" aria-hidden="true"></span>
              <span>
                改写意图已落盘，目标记录写入尚未确认；后台将按字段摘要自动收敛结果，无需手动操作。
              </span>
            </div>

            <p v-if="item.error" class="sm-detail-error">
              改写失败<template v-if="item.error.code">（{{ item.error.code }}）</template>：
              {{ item.error.message || "未知原因" }}
            </p>

            <div
              v-if="rewriteItemHasConflict(job, item)"
              class="sm-detail-section"
              data-testid="rewrite-conflict"
            >
              <div class="sm-panel">
                <h4 class="sm-panel-title">该记录在迁移后被外部修改或字段异常</h4>
                <p class="sm-panel-desc">
                  请选择「覆盖修改」对受影响字段逆映射恢复旧 URL（保留其他修改），或选择「跳过该记录」保持当前内容。必须明确选择后才可处置。
                </p>
                <ul
                  v-if="(item.conflict?.fields || []).length > 0"
                  class="sm-field-list mt-2"
                  data-testid="rewrite-conflict-fields"
                >
                  <li v-for="conflictField in item.conflict?.fields || []" :key="conflictField.path">
                    <span class="sm-code">{{ conflictField.path }}</span>
                    <VTag color="warning" variant="soft" size="sm">
                      {{ CONFLICT_REASON_LABEL[conflictField.reason] || conflictField.reason }}
                    </VTag>
                    <span>
                      当前摘要
                      <span class="sm-hash" :title="conflictField.currentHash || undefined">
                        {{ shortHash(conflictField.currentHash) }}
                      </span>
                    </span>
                    <span>
                      期望摘要
                      <span class="sm-hash" :title="conflictField.expectedHash || undefined">
                        {{ shortHash(conflictField.expectedHash) }}
                      </span>
                    </span>
                  </li>
                </ul>
              </div>

              <fieldset class="sm-radio-group">
                <legend class="sm-label">冲突处置方式（必选，无默认值）</legend>
                <label
                  v-for="action in (['OVERWRITE', 'SKIP'] as ConflictAction[])"
                  :key="action"
                  class="sm-radio-card"
                  :class="{
                    'sm-radio-card--checked': conflictAction(item) === action,
                    'sm-radio-card--disabled': isConflictLoading(item),
                  }"
                >
                  <input
                    type="radio"
                    :name="`conflict-action-${item.name}`"
                    :value="action"
                    :checked="conflictAction(item) === action"
                    :disabled="isConflictLoading(item)"
                    :data-testid="`conflict-radio-${action}-${item.name}`"
                    @change="setConflictAction(item, action)"
                  />
                  <span class="sm-radio-text">
                    <span class="sm-radio-title">{{ CONFLICT_ACTION_META[action].label }}</span>
                    <span class="sm-radio-desc">{{ CONFLICT_ACTION_META[action].description }}</span>
                  </span>
                </label>
              </fieldset>

              <div class="sm-detail-actions">
                <VButton
                  size="sm"
                  color="primary"
                  :disabled="!canResolveConflict(item)"
                  :loading="isConflictLoading(item)"
                  :data-testid="`conflict-resolve-${item.name}`"
                  @click="resolveConflict(item)"
                >
                  处置冲突
                </VButton>
              </div>
            </div>

            <div
              v-if="
                rewriteItemCanRetry(job, item) ||
                rewriteItemCanExclude(job, item) ||
                rewriteItemCanRollback(job, item)
              "
              class="sm-detail-actions"
            >
              <VButton
                v-if="rewriteItemCanRetry(job, item)"
                size="sm"
                variant="outline"
                :disabled="!!actionLoading"
                :loading="isLoading('rewrite-retry', item)"
                :data-testid="`rewrite-retry-${item.name}`"
                @click="emit('retry', item)"
              >
                重试改写
              </VButton>
              <VButton
                v-if="rewriteItemCanExclude(job, item)"
                size="sm"
                color="danger"
                variant="soft"
                :disabled="!!actionLoading"
                :loading="isLoading('rewrite-exclude', item)"
                :data-testid="`rewrite-exclude-${item.name}`"
                @click="emit('exclude', item)"
              >
                排除该改写项
              </VButton>
              <VButton
                v-if="rewriteItemCanRollback(job, item)"
                size="sm"
                variant="outline"
                :disabled="!!actionLoading"
                :loading="isLoading('rewrite-rollback', item)"
                :data-testid="`rewrite-rollback-${item.name}`"
                @click="requestRollback(item)"
              >
                回滚该记录
              </VButton>
            </div>
          </li>
        </ul>
      </div>
    </div>

    <div
      v-if="total > 0"
      class="flex justify-end border-t border-border pt-3"
      data-testid="rewrite-pagination"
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

    <VModal
      :visible="!!rollbackTarget"
      title="确认回滚该记录"
      width="600px"
      mount-to-body
      @update:visible="(value) => !value && closeRollbackConfirm()"
      @close="closeRollbackConfirm"
    >
      <div v-if="rollbackTarget" class="sm-modal-content" data-testid="rewrite-rollback-confirm-modal">
        <p class="sm-modal-desc">
          即将回滚记录
          <span class="sm-mono">{{ displayName(rollbackTarget) }}</span>
          <span class="text-foreground-muted">（{{ formatModelRef(rollbackTarget.record) }}）</span
          >。
        </p>

        <div class="sm-modal-risk">
          <strong>回滚影响：</strong>
          仅将该记录受影响字段中已改写的新链接（共替换
          {{ rollbackTarget.replacedCount ?? 0 }} 次）逆映射恢复为旧链接，不覆盖迁移后的其他外部修改，也不影响其他改写项；
          已转存的新附件不会被删除。回滚后该记录状态变为「已回滚」，不可再次回滚。
          <template v-if="(rollbackTarget.affectedAttachmentNames || []).length > 0">
            <br />
            命中附件：
            <span class="sm-mono">{{
              (rollbackTarget.affectedAttachmentNames || []).join("、")
            }}</span>
          </template>
        </div>
      </div>
      <template #footer>
        <div class="flex flex-wrap justify-end gap-2">
          <VButton
            :disabled="!!actionLoading"
            data-testid="rewrite-rollback-confirm-cancel"
            @click="closeRollbackConfirm"
          >
            取消
          </VButton>
          <VButton
            color="danger"
            :disabled="!!actionLoading"
            data-testid="rewrite-rollback-confirm-submit"
            @click="confirmRollback"
          >
            确认回滚该记录
          </VButton>
        </div>
      </template>
    </VModal>
  </section>
</template>
