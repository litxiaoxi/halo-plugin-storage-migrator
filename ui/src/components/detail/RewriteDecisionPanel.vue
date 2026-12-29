<script setup lang="ts">
import { VButton, VModal } from "@halo-dev/components";
import { computed, ref, watch } from "vue";
import type { JobDetail } from "@/api/types";

const props = withDefaults(
  defineProps<{
    job: JobDetail;
    loading?: boolean;
    error?: string | null;
  }>(),
  {
    loading: false,
    error: null,
  }
);

const emit = defineEmits<{
  (e: "decide", rewriteReferences: boolean): void;
}>();

const choice = ref<"REWRITE" | "SKIP" | "">("");
const skipConfirmVisible = ref(false);

watch(
  [() => props.job.name, () => props.job.phase],
  () => {
    choice.value = "";
    skipConfirmVisible.value = false;
  }
);

const transferredCount = computed(() => {
  if (props.job.transferredCount !== undefined && props.job.transferredCount !== null) {
    return props.job.transferredCount;
  }
  return (props.job.items ?? []).filter((item) => item.uploadState === "TRANSFERRED").length;
});

const canConfirm = computed(() => !props.loading && choice.value !== "");

function submit() {
  if (!canConfirm.value || choice.value === "") return;
  if (choice.value === "SKIP") {
    skipConfirmVisible.value = true;
    return;
  }
  emit("decide", true);
}

function closeSkipConfirm() {
  if (props.loading) return;
  skipConfirmVisible.value = false;
}

function confirmSkip() {
  if (props.loading || choice.value !== "SKIP") return;
  emit("decide", false);
}
</script>

<template>
  <section
    class="sm-panel sm-panel--plain sm-detail-section"
    data-testid="rewrite-decision-panel"
  >
    <div class="sm-detail-section-head">
      <div class="min-w-0">
        <h3 class="sm-panel-title">选择是否改写旧链接引用</h3>
        <p class="sm-panel-desc">
          附件已全部转存完成。请明确选择是否修改站点内扩展记录中的旧链接引用（无默认值），选择后将进入改写或待确认阶段。
        </p>
      </div>
      <span class="sm-chip">已转存附件 {{ transferredCount }} 个</span>
    </div>

    <div class="sm-notice sm-notice--info" role="status">
      <span class="sm-notice-dot" aria-hidden="true"></span>
      <span>
        本任务尚未结束，仍持有全局锁；完成选择前不能新建迁移任务，也不会修改任何扩展记录。
      </span>
    </div>

    <fieldset class="sm-radio-group">
      <legend class="sm-label">是否改写旧链接引用（必选，无默认值）</legend>
      <label
        class="sm-radio-card"
        :class="{ 'sm-radio-card--checked': choice === 'REWRITE' }"
      >
        <input
          v-model="choice"
          type="radio"
          name="rewrite-decision"
          value="REWRITE"
          :disabled="loading"
          data-testid="rewrite-decision-REWRITE"
        />
        <span class="sm-radio-text">
          <span class="sm-radio-title">改写旧链接引用</span>
          <span class="sm-radio-desc">
            进入改写阶段：将全部通过 Halo 公开 API 可读取且未排除的扩展记录中的旧链接原位替换为新 URL，不新建快照，不改动版本指针、发布状态或页面地址；改写完成后进入待确认。排除
            Attachment、Secret 与本插件自有数据。
          </span>
        </span>
      </label>
      <label
        class="sm-radio-card"
        :class="{ 'sm-radio-card--checked': choice === 'SKIP' }"
      >
        <input
          v-model="choice"
          type="radio"
          name="rewrite-decision"
          value="SKIP"
          :disabled="loading"
          data-testid="rewrite-decision-SKIP"
        />
        <span class="sm-radio-text">
          <span class="sm-radio-title">不改写旧链接引用</span>
          <span class="sm-radio-desc">
            只转存附件，不修改任何扩展记录。旧链接仍指向旧附件，直接进入待确认；若之后选择删除旧附件，还需额外确认旧链接将失效。
          </span>
        </span>
      </label>
    </fieldset>

    <div
      v-if="error"
      class="sm-modal-error"
      role="alert"
      data-testid="rewrite-decision-error"
    >
      {{ error }}
    </div>

    <div class="sm-detail-actions">
      <VButton
        color="primary"
        size="sm"
        :disabled="!canConfirm"
        :loading="loading"
        data-testid="rewrite-decision-submit"
        @click="submit"
      >
        确认选择并继续
      </VButton>
    </div>

    <VModal
      :visible="skipConfirmVisible"
      title="确认不改写旧链接引用"
      width="600px"
      mount-to-body
      @update:visible="(value) => (skipConfirmVisible = value)"
      @close="closeSkipConfirm"
    >
      <div class="sm-modal-content" data-testid="rewrite-skip-confirm-modal">
        <p class="sm-modal-desc">
          即将以「不改写旧链接引用」继续任务
          <span class="sm-mono">{{ job.name }}</span
          >。选择提交后不可更改，不会修改任何扩展记录中的旧链接。
        </p>

        <div class="sm-modal-risk">
          <strong>不改写影响：</strong>
          所有文章、页面、历史快照、评论、菜单、主题与插件设置等扩展记录中的旧链接将保持指向旧附件，新转存的附件
          {{ transferredCount }} 个不会被站点内容引用。
          后续在确认环节若选择删除旧附件，还需额外确认旧链接将失效；仍被旧链接引用的旧附件会按规则因被引用而保留。
        </div>

        <div v-if="error" class="sm-modal-error" role="alert" data-testid="rewrite-skip-confirm-error">
          {{ error }}
        </div>
      </div>
      <template #footer>
        <div class="flex flex-wrap justify-end gap-2">
          <VButton
            :disabled="loading"
            data-testid="rewrite-skip-confirm-cancel"
            @click="closeSkipConfirm"
          >
            返回重新选择
          </VButton>
          <VButton
            color="danger"
            :disabled="loading"
            :loading="loading"
            data-testid="rewrite-skip-confirm-submit"
            @click="confirmSkip"
          >
            确认不改写并继续
          </VButton>
        </div>
      </template>
    </VModal>
  </section>
</template>
