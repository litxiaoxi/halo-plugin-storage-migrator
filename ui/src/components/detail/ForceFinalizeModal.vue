<script setup lang="ts">
import { VButton, VModal } from "@halo-dev/components";
import { computed, ref, watch } from "vue";
import type { ForceFinalizeTarget, ItemDetail } from "@/api/types";

const props = withDefaults(
  defineProps<{
    visible: boolean;
    item: ItemDetail | null;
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
  (e: "confirm", payload: { target: ForceFinalizeTarget; reason: string }): void;
}>();

const target = ref<ForceFinalizeTarget | "">("");
const checked = ref(false);
const reason = ref("");

watch(
  () => props.visible,
  (visible) => {
    if (visible) {
      target.value = "";
      checked.value = false;
      reason.value = "";
    }
  }
);

const oldAvailable = computed(() => props.item?.oldAttachmentCleanupState === "CLEANUP_FAILED");
const newAvailable = computed(() => props.item?.targetCleanupState === "FAILED");

const canConfirm = computed(
  () =>
    !props.loading &&
    target.value !== "" &&
    checked.value &&
    reason.value.trim().length > 0
);

function close() {
  if (props.loading) return;
  emit("update:visible", false);
}

function submit() {
  if (!canConfirm.value || target.value === "") return;
  emit("confirm", { target: target.value, reason: reason.value.trim() });
}
</script>

<template>
  <VModal
    :visible="visible"
    title="强制兜底清理"
    width="640px"
    mount-to-body
    @update:visible="(value) => emit('update:visible', value)"
    @close="close"
  >
    <div class="sm-modal-content" data-testid="force-finalize-modal">
      <p v-if="item" class="sm-modal-desc">
        即将对附件项 <span class="sm-mono">{{ item.name }}</span
        >（附件 <span class="sm-mono">{{ item.attachmentName }}</span
        >）执行管理员强制兜底清理。适用于记录处于 Terminating（finalizer 删除持续报错/阻塞）或旧策略 /
        ConfigMap / handler 缺失导致无法正常删除的清理项。
      </p>

      <div class="sm-modal-risk">
        <strong>风险提示：</strong>
        该操作会移除 finalizer（如有）并直接删除指定侧的 Attachment 记录，<strong>存储对象可能残留</strong>，且不可恢复；
        操作者、时间、原因与目标将持久化记录在审计信息中。
      </div>

      <fieldset class="sm-radio-group">
        <legend class="sm-label">清理对象（必选）</legend>
        <label
          class="sm-radio-card"
          :class="{
            'sm-radio-card--checked': target === 'OLD_ATTACHMENT',
            'sm-radio-card--disabled': !oldAvailable,
          }"
        >
          <input
            v-model="target"
            type="radio"
            name="force-finalize-target"
            value="OLD_ATTACHMENT"
            :disabled="loading || !oldAvailable"
            data-testid="force-finalize-target-OLD_ATTACHMENT"
          />
          <span class="sm-radio-text">
            <span class="sm-radio-title">旧附件</span>
            <span class="sm-radio-desc">
              处理旧附件清理状态（当前：
              {{ item?.oldAttachmentCleanupState || "未知" }}；仅清理失败时可强制执行）。
            </span>
          </span>
        </label>
        <label
          class="sm-radio-card"
          :class="{
            'sm-radio-card--checked': target === 'NEW_ATTACHMENT',
            'sm-radio-card--disabled': !newAvailable,
          }"
        >
          <input
            v-model="target"
            type="radio"
            name="force-finalize-target"
            value="NEW_ATTACHMENT"
            :disabled="loading || !newAvailable"
            data-testid="force-finalize-target-NEW_ATTACHMENT"
          />
          <span class="sm-radio-text">
            <span class="sm-radio-title">新附件</span>
            <span class="sm-radio-desc">
              处理新附件清理状态（当前：{{ item?.targetCleanupState || "未知" }}；仅清理失败时可强制执行）。
            </span>
          </span>
        </label>
      </fieldset>

      <label class="sm-check sm-check--block">
        <input v-model="checked" type="checkbox" :disabled="loading" data-testid="force-finalize-confirm" />
        <span>我确认执行强制兜底清理，并已知悉存储对象可能残留、记录删除不可恢复</span>
      </label>

      <div class="sm-field">
        <label class="sm-label" for="sm-force-finalize-reason">操作原因（必填）</label>
        <textarea
          id="sm-force-finalize-reason"
          v-model="reason"
          class="sm-textarea"
          rows="3"
          placeholder="请填写强制兜底清理的原因（将记录在审计信息中）"
          :disabled="loading"
          data-testid="force-finalize-reason"
        ></textarea>
      </div>

      <div v-if="error" class="sm-modal-error" role="alert" data-testid="force-finalize-error">
        {{ error }}
      </div>
    </div>
    <template #footer>
      <div class="flex flex-wrap justify-end gap-2">
        <VButton :disabled="loading" @click="close">取消</VButton>
        <VButton
          color="danger"
          :disabled="!canConfirm"
          :loading="loading"
          data-testid="force-finalize-submit"
          @click="submit"
        >
          确认强制兜底清理
        </VButton>
      </div>
    </template>
  </VModal>
</template>
