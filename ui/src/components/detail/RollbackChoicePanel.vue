<script setup lang="ts">
import { VButton, VTag, VPagination } from "@halo-dev/components";
import { computed, ref, watch } from "vue";
import type { MigrationApiError } from "@/api/errors";
import type { ItemDetail, JobDetail, NewAttachmentDisposition } from "@/api/types";
import LoadingState from "@/components/common/LoadingState.vue";
import { safeLink, verifyMeta } from "@/utils/detail";
import { DEFAULT_PAGE_SIZE_OPTIONS } from "@/utils/pagination";

const props = withDefaults(
  defineProps<{
    job: JobDetail;
    items: ItemDetail[];
    itemsTotal: number;
    itemsPage: number;
    itemsSize: number;
    itemsLoading?: boolean;
    itemsError?: MigrationApiError | null;
    loading?: boolean;
    error?: string | null;
  }>(),
  {
    itemsLoading: false,
    itemsError: null,
    loading: false,
    error: null,
  }
);

const emit = defineEmits<{
  (e: "confirm", disposition: NewAttachmentDisposition): void;
  (e: "items-page-change", payload: { page: number; size: number }): void;
  (e: "items-reload"): void;
}>();

const disposition = ref<NewAttachmentDisposition | "">("");

watch(
  () => [props.job.name, props.job.phase],
  () => {
    disposition.value = "";
  }
);

const transferredCount = computed(() =>
  props.itemsTotal > 0 ? props.itemsTotal : props.job.transferredCount || 0
);

const canConfirm = computed(() => !props.loading && disposition.value !== "");

function submit() {
  if (!canConfirm.value || disposition.value === "") return;
  emit("confirm", disposition.value);
}

function newLink(item: { newPermalink?: string }): string | undefined {
  return safeLink(item.newPermalink);
}
</script>

<template>
  <section
    class="sm-panel sm-panel--plain sm-detail-section"
    data-testid="rollback-choice-panel"
  >
    <div class="sm-detail-section-head">
      <div class="min-w-0">
        <h3 class="sm-panel-title">选择已转存附件的去留</h3>
        <p class="sm-panel-desc">
          回滚已完成，记录字段已按逆映射恢复。以下新附件已转存到目标策略，需要您明确选择保留还是删除（无默认值）。
        </p>
      </div>
      <span class="sm-chip">已转存附件 {{ transferredCount }} 个</span>
    </div>

    <div class="sm-notice sm-notice--info" role="status">
      <span class="sm-notice-dot" aria-hidden="true"></span>
      <span>
        本任务尚未结束，需完成选择后才释放全局锁；期间不能新建迁移任务，且两种选择均不删除旧附件、不修改已恢复的记录字段。
      </span>
    </div>

    <LoadingState
      v-if="itemsLoading && items.length === 0"
      compact
      label="正在加载已转存附件…"
    />

    <div
      v-else-if="itemsError && items.length === 0"
      class="sm-notice sm-notice--danger"
      role="alert"
      data-testid="rollback-choice-items-error"
    >
      <span class="sm-notice-dot" aria-hidden="true"></span>
      <div class="flex min-w-0 flex-1 flex-col gap-1">
        <span class="font-medium text-foreground">已转存附件加载失败</span>
        <span>{{ itemsError.message }}</span>
      </div>
      <VButton size="sm" variant="outline" @click="emit('items-reload')">重试</VButton>
    </div>

    <template v-else>
      <ul v-if="items.length > 0" class="sm-list">
        <li
          v-for="item in items"
          :key="item.name"
          class="sm-list-item"
          :data-item-name="item.name"
          data-testid="rollback-choice-item"
        >
          <div class="flex min-w-0 flex-1 flex-col gap-1">
            <div class="flex flex-wrap items-center gap-2">
              <span class="font-medium text-foreground">
                {{ item.sourceSnapshot?.displayName || item.attachmentName }}
              </span>
              <span class="sm-mono text-foreground-muted">{{ item.attachmentName }}</span>
              <span aria-hidden="true" class="text-foreground-muted">→</span>
              <span class="sm-mono text-foreground-secondary">{{ item.newAttachmentName || "—" }}</span>
              <VTag
                v-if="item.verifyStatus"
                :color="verifyMeta(item.verifyStatus).color"
                variant="soft"
                size="sm"
              >
                {{ verifyMeta(item.verifyStatus).label }}
              </VTag>
            </div>
            <div class="sm-detail-meta">
              <a
                v-if="newLink(item)"
                :href="newLink(item)"
                class="text-link hover:underline"
                target="_blank"
                rel="noopener noreferrer"
              >
                {{ item.newPermalink }}
              </a>
              <span v-else class="sm-mono">{{ item.newPermalink || "—" }}</span>
            </div>
          </div>
        </li>
      </ul>
      <div v-else class="text-xs text-foreground-muted">当前没有已转存的新附件。</div>

      <div
        v-if="itemsTotal > 0"
        class="flex justify-end border-t border-border pt-3"
        data-testid="rollback-choice-pagination"
      >
        <VPagination
          :page="itemsPage"
          :size="itemsSize"
          :total="itemsTotal"
          :size-options="DEFAULT_PAGE_SIZE_OPTIONS"
          @change="emit('items-page-change', $event)"
        />
      </div>
    </template>

    <fieldset class="sm-radio-group">
      <legend class="sm-label">已转存附件去留（必选，无默认值）</legend>
      <label
        class="sm-radio-card"
        :class="{ 'sm-radio-card--checked': disposition === 'KEEP_NEW' }"
      >
        <input
          v-model="disposition"
          type="radio"
          name="rollback-new-attachment-disposition"
          value="KEEP_NEW"
          :disabled="loading"
          data-testid="rollback-choice-KEEP_NEW"
        />
        <span class="sm-radio-text">
          <span class="sm-radio-title">保留已经转存的附件</span>
          <span class="sm-radio-desc">
            新附件作为普通附件留在目标策略（保留来源与血统注解），任务转为已回滚并释放锁。
          </span>
        </span>
      </label>
      <label
        class="sm-radio-card"
        :class="{ 'sm-radio-card--checked': disposition === 'DELETE_NEW' }"
      >
        <input
          v-model="disposition"
          type="radio"
          name="rollback-new-attachment-disposition"
          value="DELETE_NEW"
          :disabled="loading"
          data-testid="rollback-choice-DELETE_NEW"
        />
        <span class="sm-radio-text">
          <span class="sm-radio-title">删除已经转存的附件</span>
          <span class="sm-radio-desc">
            进入回滚清理阶段，逐个删除新附件；仍被任意非排除记录引用时标记「因被引用保留」，共享存储对象标记保留，清理失败项可在任务结束后重试。
          </span>
        </span>
      </label>
    </fieldset>

    <div v-if="error" class="sm-modal-error" role="alert" data-testid="rollback-choice-error">
      {{ error }}
    </div>

    <div class="sm-detail-actions">
      <VButton
        color="primary"
        size="sm"
        :disabled="!canConfirm"
        :loading="loading"
        data-testid="rollback-choice-submit"
        @click="submit"
      >
        确认去留并继续
      </VButton>
    </div>
  </section>
</template>
