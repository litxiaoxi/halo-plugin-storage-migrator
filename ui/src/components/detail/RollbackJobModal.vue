<script setup lang="ts">
import { VButton, VModal, VTag, VPagination } from "@halo-dev/components";
import { computed, ref, watch } from "vue";
import type { JobDetail, RollbackWarningsResult } from "@/api/types";
import { formatDateTime } from "@/utils/format";
import { useClientPagination } from "@/utils/pagination";

const props = withDefaults(
  defineProps<{
    visible: boolean;
    job: JobDetail;
    warnings: RollbackWarningsResult | null;
    checking?: boolean;
    submitting?: boolean;
    error?: string | null;
  }>(),
  {
    checking: false,
    submitting: false,
    error: null,
  }
);

const emit = defineEmits<{
  (e: "update:visible", value: boolean): void;
  (e: "recheck"): void;
  (e: "confirm"): void;
}>();

const checked = ref(false);

watch(
  () => props.visible,
  (visible) => {
    if (visible) {
      checked.value = false;
    }
  }
);

const warningList = computed(() => props.warnings?.warnings ?? []);

const {
  page: warningsPage,
  size: warningsSize,
  sizeOptions: warningsSizeOptions,
  total: warningsTotal,
  pagedItems: pagedWarnings,
  onPageChange: onWarningsPageChange,
  reset: resetWarningsPage,
} = useClientPagination(warningList, 10, [10, 20, 50]);

watch(
  () => props.warnings,
  () => resetWarningsPage()
);

const canConfirm = computed(
  () => !props.checking && !props.submitting && !props.error && checked.value
);

function close() {
  if (props.submitting) return;
  emit("update:visible", false);
}

function submit() {
  if (!canConfirm.value) return;
  emit("confirm");
}
</script>

<template>
  <VModal
    :visible="visible"
    title="回滚整个任务"
    width="680px"
    mount-to-body
    @update:visible="(value) => emit('update:visible', value)"
    @close="close"
  >
    <div class="sm-modal-content" data-testid="rollback-modal">
      <p class="sm-modal-desc">
        回滚任务 <span class="sm-mono">{{ job.name }}</span>
        将按固化映射逆映射恢复全部已改写记录受影响字段（仅替换新 URL 为旧 URL），不覆盖外部修改。
        回滚不会删除已转存的新附件，也不会修改旧附件与源对象；存在已转存新附件时，回滚完成后还需选择其去留。
      </p>

      <div v-if="job.phase === 'RUNNING' || job.phase === 'PAUSED' || job.phase === 'PARTIALLY_FAILED'" class="sm-notice" role="status">
        <span class="sm-notice-dot" aria-hidden="true"></span>
        <span>回滚会先停止调度并等待在途上传收敛；尚未写入的记录不会触碰目标记录。</span>
      </div>

      <div v-if="checking" class="sm-notice" role="status" data-testid="rollback-checking">
        <span class="sm-notice-dot" aria-hidden="true"></span>
        <span>正在检查旧附件状态，请稍候…</span>
      </div>

      <template v-else>
        <div
          v-if="warningList.length > 0"
          class="sm-modal-risk"
          role="alert"
          data-testid="rollback-warnings"
        >
          <strong>旧链接可能失效：</strong>
          以下旧附件在迁移期间发生缺失或变化，回滚后旧链接可能失效，请确认后再继续：
          <ul class="m-0 mt-1 flex list-none flex-col gap-1 p-0">
            <li
              v-for="warning in pagedWarnings"
              :key="`${warning.itemName}-${warning.attachmentName}`"
            >
              <span class="sm-mono">{{ warning.attachmentName }}</span>
              <VTag
                :color="warning.status === 'MISSING' ? 'danger' : 'warning'"
                variant="soft"
                size="sm"
              >
                {{ warning.status === "MISSING" ? "已缺失" : "已变化" }}
              </VTag>
              <span v-if="(warning.changedFields || []).length > 0">
                （{{ warning.changedFields.join("、") }}）
              </span>
            </li>
          </ul>
          <div
            v-if="warningsTotal > 0"
            class="mt-1 flex justify-end"
            data-testid="rollback-warnings-pagination"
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
        <div v-else class="sm-notice" role="status" data-testid="rollback-no-warnings">
          <span class="sm-notice-dot" aria-hidden="true"></span>
          <span>
            未发现旧附件缺失或变化{{ warnings?.checkedAt ? `（检查时间 ${formatDateTime(warnings.checkedAt)}）` : "" }}。
          </span>
        </div>
      </template>

      <label class="sm-check sm-check--block">
        <input
          v-model="checked"
          type="checkbox"
          :disabled="checking || submitting"
          data-testid="rollback-confirm-check"
        />
        <span>
          我确认回滚整个任务，并了解回滚后旧链接可能失效、已转存的新附件需在回滚完成后另行选择去留
        </span>
      </label>

      <div v-if="error" class="sm-modal-error" role="alert" data-testid="rollback-error">
        {{ error }}
      </div>
    </div>
    <template #footer>
      <div class="flex flex-wrap justify-end gap-2">
        <VButton :disabled="submitting" @click="close">暂不回滚</VButton>
        <VButton
          size="sm"
          variant="outline"
          :disabled="checking || submitting"
          data-testid="rollback-recheck"
          @click="emit('recheck')"
        >
          重新检查
        </VButton>
        <VButton
          color="danger"
          :disabled="!canConfirm"
          :loading="submitting"
          data-testid="rollback-submit"
          @click="submit"
        >
          确认回滚
        </VButton>
      </div>
    </template>
  </VModal>
</template>
