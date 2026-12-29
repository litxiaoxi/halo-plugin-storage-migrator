<script setup lang="ts">
import { VTag } from "@halo-dev/components";
import type { PolicySummary } from "@/api/types";
import EmptyState from "@/components/common/EmptyState.vue";
import { describePolicyConstraints, validatorSourceLabel } from "@/utils/policy";

const props = defineProps<{
  policies: PolicySummary[];
  sourcePolicyName: string;
  targetPolicyName: string;
}>();

const emit = defineEmits<{
  (e: "update:target-policy-name", value: string): void;
}>();

function onTargetChange(name: string) {
  if (name === props.sourcePolicyName) return;
  emit("update:target-policy-name", name);
}
</script>

<template>
  <div class="flex flex-col gap-4">
    <section class="sm-panel sm-panel--plain" aria-label="目标存储策略">
      <h3 class="sm-panel-title">选择目标存储策略</h3>
      <p class="sm-panel-desc">
        目标策略不能与源策略相同。目标策略的限制仅用于兼容性预检与上传；无法识别的配置字段不参与判定，运行时失败由失败处理流程兜底。
      </p>

      <EmptyState
        v-if="policies.length === 0"
        title="暂无可用目标策略"
        message="请先在 Halo 后台创建其他存储策略。"
      />

      <div v-else class="mt-3 flex flex-col gap-2" role="radiogroup" aria-label="目标存储策略">
        <label
          v-for="policy in policies"
          :key="policy.name"
          class="sm-list-item cursor-pointer"
          :class="{
            'sm-list-item--selected': targetPolicyName === policy.name,
            'sm-list-item--muted': policy.name === sourcePolicyName,
          }"
          :data-policy-name="policy.name"
        >
          <input
            type="radio"
            name="sm-target-policy"
            class="mt-1.5 h-4 w-4 shrink-0"
            :value="policy.name"
            :checked="targetPolicyName === policy.name"
            :disabled="policy.name === sourcePolicyName"
            :data-testid="`target-policy-radio-${policy.name}`"
            @change="onTargetChange(policy.name)"
          />
          <div class="flex min-w-0 flex-1 flex-col gap-1">
            <div class="flex flex-wrap items-center gap-2">
              <span class="font-medium text-foreground">{{ policy.displayName }}</span>
              <span class="sm-mono text-foreground-muted">{{ policy.name }}</span>
              <VTag color="neutral" variant="soft" size="sm">{{ policy.templateName }}</VTag>
              <VTag
                v-if="policy.name === sourcePolicyName"
                color="neutral"
                variant="soft"
                size="sm"
              >
                源策略（不可选）
              </VTag>
            </div>
            <div class="sm-chip-row">
              <span class="sm-chip">校验器 {{ validatorSourceLabel(policy.validatorSource) }}</span>
              <span
                v-for="text in describePolicyConstraints(policy)"
                :key="text"
                class="sm-chip"
              >
                {{ text }}
              </span>
            </div>
          </div>
        </label>
      </div>
      <p v-if="!targetPolicyName" class="sm-help mt-3">请选择目标存储策略后继续。</p>
    </section>
  </div>
</template>
