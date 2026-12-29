<script setup lang="ts">
import { VButton, VModal } from "@halo-dev/components";
import { computed, ref, watch } from "vue";
import type { JobDetail, NewAttachmentDisposition } from "@/api/types";
import { phaseMeta } from "@/utils/phase";

const props = withDefaults(
  defineProps<{
    visible: boolean;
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
  (e: "update:visible", value: boolean): void;
  (e: "confirm", disposition: NewAttachmentDisposition): void;
}>();

const disposition = ref<NewAttachmentDisposition | "">("");

watch(
  () => props.visible,
  (visible) => {
    if (visible) {
      disposition.value = "";
    }
  }
);

const transferredCount = computed(() => props.job.transferredCount ?? 0);

const canConfirm = computed(
  () => !props.loading && disposition.value !== ""
);

function close() {
  if (props.loading) return;
  emit("update:visible", false);
}

function submit() {
  if (!canConfirm.value || disposition.value === "") return;
  emit("confirm", disposition.value);
}
</script>

<template>
  <VModal
    :visible="visible"
    title="取消迁移任务"
    width="660px"
    mount-to-body
    @update:visible="(value) => emit('update:visible', value)"
    @close="close"
  >
    <div class="sm-modal-content" data-testid="cancel-modal">
      <p class="sm-modal-desc">
        即将取消任务 <span class="sm-mono">{{ job.name }}</span
        >（当前阶段：{{ phaseMeta(job.phase).label }}）。取消会立即停止后续转存并收敛在途上传，需要您明确选择已转存附件的去留。
      </p>

      <div class="sm-modal-risk">
        <strong>取消影响：</strong>
        停止后续转存，尚未开始的附件不会继续转存；不改写任何非本插件自有的扩展记录；旧附件与源存储对象全部保留；
        在途上传若随后成功也纳入本次选择；选择删除已经转存的附件后不可恢复（对应新附件记录与目标存储对象将被删除，
        共享存储对象等按规则保留）；任务结束前不能新建迁移任务。
      </div>

      <div class="sm-detail-meta" data-testid="cancel-transferred-count">
        当前已转存附件：{{ transferredCount }} 个
      </div>

      <fieldset class="sm-radio-group">
        <legend class="sm-label">已转存附件去留（必选，无默认值）</legend>
        <label
          class="sm-radio-card"
          :class="{ 'sm-radio-card--checked': disposition === 'KEEP_NEW' }"
        >
          <input
            v-model="disposition"
            type="radio"
            name="cancel-new-attachment-disposition"
            value="KEEP_NEW"
            :disabled="loading"
            data-testid="cancel-disposition-KEEP_NEW"
          />
          <span class="sm-radio-text">
            <span class="sm-radio-title">保留已经转存的附件</span>
            <span class="sm-radio-desc">
              已转存的新附件作为普通附件保留在目标策略（保留来源与血统注解），本次新增 URL 台账节点标记为已吊销。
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
            name="cancel-new-attachment-disposition"
            value="DELETE_NEW"
            :disabled="loading"
            data-testid="cancel-disposition-DELETE_NEW"
          />
          <span class="sm-radio-text">
            <span class="sm-radio-title">删除已经转存的附件</span>
            <span class="sm-radio-desc">
              取消后进入清理阶段，逐项删除已转存的新附件记录与目标对象；共享存储对象会保留并标注，清理失败项可在任务结束后重试清理。此选择不可恢复。
            </span>
          </span>
        </label>
      </fieldset>

      <div v-if="error" class="sm-modal-error" role="alert" data-testid="cancel-error">
        {{ error }}
      </div>
    </div>
    <template #footer>
      <div class="flex flex-wrap justify-end gap-2">
        <VButton :disabled="loading" @click="close">暂不取消</VButton>
        <VButton
          color="danger"
          :disabled="!canConfirm"
          :loading="loading"
          data-testid="cancel-submit"
          @click="submit"
        >
          确认取消任务
        </VButton>
      </div>
    </template>
  </VModal>
</template>
