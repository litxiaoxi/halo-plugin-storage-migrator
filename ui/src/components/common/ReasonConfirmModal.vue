<script setup lang="ts">
import { VButton, VModal } from "@halo-dev/components";
import { computed, ref, watch } from "vue";

const props = withDefaults(
  defineProps<{
    visible: boolean;
    title: string;
    description?: string;
    confirmLabel?: string;
    danger?: boolean;
    riskText?: string;
    checkboxLabel?: string;
    requireReason?: boolean;
    reasonLabel?: string;
    reasonPlaceholder?: string;
    loading?: boolean;
    error?: string | null;
  }>(),
  {
    description: "",
    confirmLabel: "确认",
    danger: true,
    riskText: "",
    checkboxLabel: "我确认执行此操作，并了解其影响",
    requireReason: true,
    reasonLabel: "操作原因",
    reasonPlaceholder: "请填写本次操作的原因（必填，将记录在审计信息中）",
    loading: false,
    error: null,
  }
);

const emit = defineEmits<{
  (e: "update:visible", value: boolean): void;
  (e: "close"): void;
  (e: "confirm", payload: { reason: string }): void;
}>();

const checked = ref(false);
const reason = ref("");

watch(
  () => props.visible,
  (visible) => {
    if (visible) {
      checked.value = false;
      reason.value = "";
    }
  }
);

const canConfirm = computed(() => {
  if (props.loading) return false;
  if (!checked.value) return false;
  if (props.requireReason && !reason.value.trim()) return false;
  return true;
});

function close() {
  if (props.loading) return;
  emit("update:visible", false);
  emit("close");
}

function submit() {
  if (!canConfirm.value) return;
  emit("confirm", { reason: reason.value.trim() });
}
</script>

<template>
  <VModal
    :visible="visible"
    :title="title"
    width="560px"
    mount-to-body
    @update:visible="(value) => emit('update:visible', value)"
    @close="close"
  >
    <div class="sm-modal-content">
      <p v-if="description" class="sm-modal-desc">{{ description }}</p>
      <div v-if="riskText" class="sm-modal-risk">
        <strong>风险提示：</strong>{{ riskText }}
      </div>
      <label class="sm-check sm-check--block">
        <input v-model="checked" type="checkbox" :disabled="loading" />
        <span>{{ checkboxLabel }}</span>
      </label>
      <div v-if="requireReason" class="sm-field">
        <label class="sm-label" for="sm-reason-confirm-input">{{ reasonLabel }}</label>
        <textarea
          id="sm-reason-confirm-input"
          v-model="reason"
          class="sm-textarea"
          rows="3"
          :placeholder="reasonPlaceholder"
          :disabled="loading"
        ></textarea>
      </div>
      <div v-if="error" class="sm-modal-error" role="alert">{{ error }}</div>
    </div>
    <template #footer>
      <div class="flex flex-wrap justify-end gap-2">
        <VButton :disabled="loading" @click="close">取消</VButton>
        <VButton
          :color="danger ? 'danger' : 'primary'"
          :disabled="!canConfirm"
          :loading="loading"
          @click="submit"
        >
          {{ confirmLabel }}
        </VButton>
      </div>
    </template>
  </VModal>
</template>
