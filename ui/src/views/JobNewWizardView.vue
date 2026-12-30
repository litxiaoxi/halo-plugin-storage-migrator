<script setup lang="ts">
import { VButton, VCard, VPageHeader, VPageShell } from "@halo-dev/components";
import { computed, onMounted, ref, watch } from "vue";
import { useRouter } from "vue-router";
import RiArrowLeftLine from "~icons/ri/arrow-left-line";
import RiArrowRightLine from "~icons/ri/arrow-right-line";
import RiFolderTransferLine from "~icons/ri/folder-transfer-line";
import { storageMigratorApi } from "@/api/client";
import {
  ERROR_CODES,
  normalizeApiError,
  notifyApiError,
  notifySuccess,
  notifyWarning,
  type MigrationApiError,
} from "@/api/errors";
import type {
  AttachmentGroupSummary,
  AttachmentSummary,
  PolicySummary,
  PrecheckResponse,
  PreviewResponse,
} from "@/api/types";
import StepNav, { type StepItem } from "@/components/common/StepNav.vue";
import WizardStepAttachments from "@/components/wizard/WizardStepAttachments.vue";
import WizardStepPrecheck from "@/components/wizard/WizardStepPrecheck.vue";
import WizardStepPreview from "@/components/wizard/WizardStepPreview.vue";
import WizardStepTarget from "@/components/wizard/WizardStepTarget.vue";
import {
  activeJobNameFrom,
  buildSubmitErrorView,
  type SubmitErrorView,
} from "@/utils/wizard";

const ATTACHMENT_PAGE_SIZE = 10;

const STEPS: StepItem[] = [
  {
    key: "attachments",
    title: "选择源策略与附件",
    description: "选择源策略并勾选旧附件",
  },
  {
    key: "target",
    title: "选择目标策略",
    description: "目标策略不可与源策略相同",
  },
  {
    key: "precheck",
    title: "兼容性预检",
    description: "逐项校验限制与源链接警告",
  },
  {
    key: "preview",
    title: "影响面预检与提交",
    description: "确认受影响记录后提交",
  },
];

const router = useRouter();

const step = ref(0);
const maxStepReached = ref(0);

// ------------------------------------------------------------------ policies
const policies = ref<PolicySummary[]>([]);
const policiesLoading = ref(false);
const policiesError = ref<MigrationApiError | null>(null);

async function loadPolicies() {
  policiesLoading.value = true;
  try {
    const response = await storageMigratorApi.listPolicies();
    policies.value = response.items ?? [];
    policiesError.value = null;
  } catch (error) {
    policiesError.value = normalizeApiError(error, "存储策略加载失败");
  } finally {
    policiesLoading.value = false;
  }
}

// ------------------------------------------------------------------- groups
const groups = ref<AttachmentGroupSummary[]>([]);

async function loadGroups() {
  try {
    const response = await storageMigratorApi.listAttachmentGroups();
    groups.value = response.items ?? [];
  } catch {
    // Group filtering options are optional; fall back to no group filter.
    groups.value = [];
  }
}

// ------------------------------------------------------------- wizard state
const sourcePolicyName = ref("");
const targetPolicyName = ref("");
const selectedNames = ref<string[]>([]);
const acceptedNames = ref<string[]>([]);

// -------------------------------------------------------------- attachments
const attachments = ref<AttachmentSummary[]>([]);
const attachmentsTotal = ref(0);
const attachmentsPage = ref(1);
const attachmentsSize = ref(ATTACHMENT_PAGE_SIZE);
const attachmentsLoading = ref(false);
const attachmentsLoaded = ref(false);
const attachmentsError = ref<MigrationApiError | null>(null);
const attachmentSizes = ref<Record<string, number>>({});
const keyword = ref("");
const mediaType = ref("");
const groupName = ref("");
const referenceStatsLoading = ref(false);
const referenceStatsError = ref(false);
const referenceStatsAttempted = ref<string[]>([]);
const referenceStatsTotal = ref<number | null>(null);
let attachmentSeq = 0;
let referenceStatsSeq = 0;

function resetAttachmentList() {
  attachmentSeq += 1;
  referenceStatsSeq += 1;
  attachments.value = [];
  attachmentsTotal.value = 0;
  attachmentsLoaded.value = false;
  attachmentsError.value = null;
  attachmentsLoading.value = false;
  referenceStatsLoading.value = false;
  referenceStatsError.value = false;
  referenceStatsAttempted.value = [];
  referenceStatsTotal.value = null;
}

async function fetchReferenceStats(listRequestId: number, names: string[]) {
  const seq = ++referenceStatsSeq;
  if (names.length === 0) {
    referenceStatsLoading.value = false;
    referenceStatsError.value = false;
    return;
  }
  referenceStatsAttempted.value = [...names];
  referenceStatsTotal.value = null;
  referenceStatsLoading.value = true;
  referenceStatsError.value = false;
  try {
    const stats = await storageMigratorApi.attachmentReferenceStats({
      attachmentNames: names,
    });
    if (seq !== referenceStatsSeq || listRequestId !== attachmentSeq) return;
    const byName = stats ?? {};
    // Missing entries (e.g. an attachment deleted between listing and stats)
    // must not render as zero references; mark them unavailable instead.
    const incomplete = names.some((name) => !byName[name]);
    referenceStatsError.value = incomplete;
    referenceStatsTotal.value = names.reduce(
      (sum, name) => sum + (byName[name]?.referencedRecordCount ?? 0),
      0
    );
    if (Object.keys(byName).length > 0) {
      attachments.value = attachments.value.map((item) =>
        byName[item.name] ? { ...item, referenceStats: byName[item.name] } : item
      );
    }
  } catch {
    if (seq === referenceStatsSeq && listRequestId === attachmentSeq) {
      referenceStatsError.value = true;
    }
  } finally {
    if (seq === referenceStatsSeq) {
      referenceStatsLoading.value = false;
    }
  }
}

async function fetchAttachments() {
  const policy = sourcePolicyName.value;
  if (!policy) {
    resetAttachmentList();
    return;
  }
  const requestId = ++attachmentSeq;
  referenceStatsAttempted.value = [];
  referenceStatsError.value = false;
  referenceStatsTotal.value = null;
  attachmentsLoading.value = true;
  attachmentsError.value = null;
  try {
    const result = await storageMigratorApi.listAttachments({
      policy,
      keyword: keyword.value || undefined,
      mediaType: mediaType.value || undefined,
      groupName: groupName.value || undefined,
      page: attachmentsPage.value,
      size: attachmentsSize.value,
    });
    if (requestId !== attachmentSeq) return;
    attachments.value = result.items ?? [];
    attachmentsTotal.value = result.total ?? 0;
    const nextSizes = { ...attachmentSizes.value };
    for (const item of attachments.value) {
      if (typeof item.size === "number") {
        nextSizes[item.name] = item.size;
      }
    }
    attachmentSizes.value = nextSizes;
    attachmentsLoaded.value = true;
    attachmentsError.value = null;
    referenceStatsError.value = false;
  } catch (error) {
    if (requestId !== attachmentSeq) return;
    attachmentsError.value = normalizeApiError(error, "附件列表加载失败");
    attachmentsLoaded.value = false;
    referenceStatsLoading.value = false;
    referenceStatsError.value = false;
  } finally {
    if (requestId === attachmentSeq) {
      attachmentsLoading.value = false;
    }
  }
}

const selectingAll = ref(false);
let selectAllSeq = 0;

function cancelSelectAll() {
  selectAllSeq += 1;
  selectingAll.value = false;
}

async function handleSelectAllPolicy() {
  const policy = sourcePolicyName.value;
  if (!policy) return;
  const seq = ++selectAllSeq;
  selectingAll.value = true;
  try {
    const result = await storageMigratorApi.listAttachments({
      policy,
      keyword: keyword.value || undefined,
      mediaType: mediaType.value || undefined,
      groupName: groupName.value || undefined,
      page: 0,
    });
    if (seq !== selectAllSeq || policy !== sourcePolicyName.value) return;
    const items = result.items ?? [];
    const nextSizes = { ...attachmentSizes.value };
    const nextNames = new Set(selectedNames.value);
    for (const item of items) {
      nextNames.add(item.name);
      if (typeof item.size === "number") {
        nextSizes[item.name] = item.size;
      }
    }
    attachmentSizes.value = nextSizes;
    selectedNames.value = [...nextNames];
  } catch (error) {
    if (seq !== selectAllSeq) return;
    notifyApiError(normalizeApiError(error, "选择全部附件失败"));
  } finally {
    if (seq === selectAllSeq) {
      selectingAll.value = false;
    }
  }
}

async function handleSourceChange(name: string) {
  if (name === sourcePolicyName.value) return;
  cancelSelectAll();
  sourcePolicyName.value = name;
  if (targetPolicyName.value === name) {
    targetPolicyName.value = "";
  }
  selectedNames.value = [];
  keyword.value = "";
  mediaType.value = "";
  groupName.value = "";
  attachmentsPage.value = 1;
  attachmentSizes.value = {};
  resetAttachmentList();
  if (name) {
    await fetchAttachments();
  }
}

const selectedTotalSize = computed(() =>
  selectedNames.value.reduce((sum, name) => sum + (attachmentSizes.value[name] ?? 0), 0)
);

function handleSearch(payload: {
  keyword: string;
  mediaType: string;
  groupName: string;
}) {
  cancelSelectAll();
  keyword.value = payload.keyword;
  mediaType.value = payload.mediaType;
  groupName.value = payload.groupName;
  attachmentsPage.value = 1;
  resetAttachmentList();
  void fetchAttachments();
}

function handleAttachmentsPageChange(payload: { page: number; size: number }) {
  attachmentsPage.value = payload.page;
  attachmentsSize.value = payload.size;
  resetAttachmentList();
  void fetchAttachments();
}

function retryAttachments() {
  resetAttachmentList();
  void fetchAttachments();
}

function onSelectionUpdate(value: string[]) {
  selectedNames.value = [...new Set(value)];
}

function handleReferenceStats() {
  // Stats are for every selected attachment, including those on other pages.
  void fetchReferenceStats(attachmentSeq, [...selectedNames.value]);
}

function onTargetUpdate(value: string) {
  targetPolicyName.value = value === sourcePolicyName.value ? "" : value;
}

function onAcceptedUpdate(value: string[]) {
  const compatible = new Set(
    (precheckResult.value?.items ?? [])
      .filter((item) => item.result === "COMPATIBLE")
      .map((item) => item.attachmentName)
  );
  acceptedNames.value = [...new Set(value)].filter((name) => compatible.has(name));
}

// -------------------------------------------------------------- precheck
const precheckKey = computed(
  () =>
    `${sourcePolicyName.value}\u0000${targetPolicyName.value}\u0000${[...selectedNames.value]
      .sort()
      .join(",")}`
);
const precheckResult = ref<PrecheckResponse | null>(null);
const precheckResultKey = ref<string | null>(null);
const precheckLoading = ref(false);
const precheckError = ref<MigrationApiError | null>(null);
let precheckSeq = 0;

const precheckValid = computed(
  () => !!precheckResult.value && precheckResultKey.value === precheckKey.value
);

function invalidatePrecheck() {
  precheckSeq += 1;
  precheckResult.value = null;
  precheckResultKey.value = null;
  precheckError.value = null;
  precheckLoading.value = false;
}

async function loadPrecheck() {
  if (!sourcePolicyName.value || !targetPolicyName.value || selectedNames.value.length === 0) {
    return;
  }
  const key = precheckKey.value;
  const requestId = ++precheckSeq;
  precheckLoading.value = true;
  precheckError.value = null;
  try {
    const result = await storageMigratorApi.precheck({
      sourcePolicyName: sourcePolicyName.value,
      targetPolicyName: targetPolicyName.value,
      attachmentNames: [...selectedNames.value],
    });
    if (requestId !== precheckSeq) return;
    precheckResult.value = result;
    precheckResultKey.value = key;
    precheckError.value = null;
    acceptedNames.value = (result.items ?? [])
      .filter((item) => item.result === "COMPATIBLE")
      .map((item) => item.attachmentName);
  } catch (error) {
    if (requestId !== precheckSeq) return;
    precheckResult.value = null;
    precheckResultKey.value = null;
    precheckError.value = normalizeApiError(error, "兼容性预检失败");
  } finally {
    if (requestId === precheckSeq) {
      precheckLoading.value = false;
    }
  }
}

function retryPrecheck() {
  void loadPrecheck();
}

// --------------------------------------------------------------- preview
const previewKey = computed(
  () =>
    `${sourcePolicyName.value}\u0000${targetPolicyName.value}\u0000${[...acceptedNames.value]
      .sort()
      .join(",")}`
);
const previewResult = ref<PreviewResponse | null>(null);
const previewResultKey = ref<string | null>(null);
const previewLoading = ref(false);
const previewError = ref<MigrationApiError | null>(null);
let previewSeq = 0;

const previewValid = computed(
  () => !!previewResult.value && previewResultKey.value === previewKey.value
);

function invalidatePreview() {
  previewSeq += 1;
  previewResult.value = null;
  previewResultKey.value = null;
  previewError.value = null;
  previewLoading.value = false;
}

async function loadPreview() {
  if (!sourcePolicyName.value || !targetPolicyName.value || acceptedNames.value.length === 0) {
    return;
  }
  if (!precheckValid.value) {
    return;
  }
  const key = previewKey.value;
  const requestId = ++previewSeq;
  previewLoading.value = true;
  previewError.value = null;
  submitError.value = null;
  try {
    const result = await storageMigratorApi.preview({
      sourcePolicyName: sourcePolicyName.value,
      targetPolicyName: targetPolicyName.value,
      attachmentNames: [...acceptedNames.value],
      options: { rewriteReferences: true },
    });
    if (requestId !== previewSeq) return;
    previewResult.value = result;
    previewResultKey.value = key;
    previewError.value = null;
  } catch (error) {
    if (requestId !== previewSeq) return;
    previewResult.value = null;
    previewResultKey.value = null;
    previewError.value = normalizeApiError(error, "影响面预检失败");
  } finally {
    if (requestId === previewSeq) {
      previewLoading.value = false;
    }
  }
}

function retryPreview() {
  void loadPreview();
}

// --------------------------------------------------------------- submission
const submitting = ref(false);
const submitError = ref<MigrationApiError | null>(null);

const submitErrorView = computed<SubmitErrorView | null>(() =>
  submitError.value ? buildSubmitErrorView(submitError.value) : null
);

const canSubmit = computed(
  () =>
    step.value === 3 &&
    precheckValid.value &&
    previewValid.value &&
    !previewLoading.value &&
    !previewError.value &&
    acceptedNames.value.length > 0 &&
    !submitting.value
);

const submitHint = computed(() => {
  if (step.value !== 3) return "";
  if (previewLoading.value) return "正在计算影响面，完成后可提交任务。";
  if (previewError.value) return "影响面预检失败，请重试后再提交。";
  if (!previewValid.value) return "条件已变化，正在重新计算影响面，完成后可提交。";
  if (acceptedNames.value.length === 0) return "没有已选的可转存附件，请返回上一步选择。";
  if (!canSubmit.value) return "当前条件尚未满足提交要求，请返回检查。";
  return "确认影响面结果后提交，提交后将立即开始转存。";
});

async function submitJob() {
  if (!canSubmit.value) return;
  submitting.value = true;
  submitError.value = null;
  try {
    const created = await storageMigratorApi.createJob({
      sourcePolicyName: sourcePolicyName.value,
      targetPolicyName: targetPolicyName.value,
      attachmentNames: [...acceptedNames.value],
    });
    notifySuccess("迁移任务已创建，正在开始转存");
    await router.push({ name: "StorageMigratorJobDetail", params: { name: created.name } });
  } catch (raw) {
    const error = normalizeApiError(raw, "创建迁移任务失败");
    if (error.code === ERROR_CODES.TASK_ALREADY_ACTIVE) {
      const activeName = activeJobNameFrom(error);
      notifyWarning(error.message || "已有未收尾的迁移任务");
      if (activeName) {
        await router.push({
          name: "StorageMigratorJobDetail",
          params: { name: activeName },
        });
        return;
      }
    } else {
      notifyApiError(error);
    }
    submitError.value = error;
  } finally {
    submitting.value = false;
  }
}

// --------------------------------------------------------------- navigation
const canGoNext = computed(() => {
  if (step.value === 0) {
    return !!sourcePolicyName.value && selectedNames.value.length > 0;
  }
  if (step.value === 1) {
    return !!targetPolicyName.value && targetPolicyName.value !== sourcePolicyName.value;
  }
  if (step.value === 2) {
    return precheckValid.value && !precheckLoading.value && acceptedNames.value.length > 0;
  }
  return false;
});

const nextLabel = computed(() => {
  if (step.value === 0) return "下一步：选择目标策略";
  if (step.value === 1) return "下一步：兼容性预检";
  return "下一步：影响面预检";
});

function nextStep() {
  if (!canGoNext.value) return;
  if (step.value === 0) {
    step.value = 1;
    maxStepReached.value = Math.max(maxStepReached.value, 1);
    return;
  }
  if (step.value === 1) {
    step.value = 2;
    maxStepReached.value = Math.max(maxStepReached.value, 2);
    if (!precheckValid.value) {
      void loadPrecheck();
    }
    return;
  }
  if (step.value === 2) {
    step.value = 3;
    maxStepReached.value = Math.max(maxStepReached.value, 3);
    if (!previewValid.value) {
      void loadPreview();
    }
  }
}

function prevStep() {
  if (step.value > 0) {
    step.value -= 1;
  }
}

function selectStep(index: number) {
  if (index === step.value || index > maxStepReached.value) return;
  if (index >= 2 && !precheckValid.value) {
    step.value = 1;
    return;
  }
  step.value = index;
  if (index === 3 && !previewValid.value && !previewLoading.value) {
    void loadPreview();
  }
}

function goBackToList() {
  void router.push({ name: "StorageMigrator" });
}

// ------------------------------------------------------- invalidation watchers
watch(precheckKey, () => {
  invalidatePrecheck();
  invalidatePreview();
  acceptedNames.value = [];
  submitError.value = null;
  maxStepReached.value = step.value;
  if (step.value === 2) {
    void loadPrecheck();
  }
});

watch(previewKey, () => {
  invalidatePreview();
  submitError.value = null;
  if (step.value === 3 && precheckValid.value && acceptedNames.value.length > 0) {
    void loadPreview();
  }
});

onMounted(() => {
  void loadPolicies();
  void loadGroups();
});
</script>

<template>
  <VPageShell>
    <template #header>
      <VPageHeader
        title="新建迁移任务"
        subtitle="选择源策略与附件、目标策略，完成兼容性与影响面预检后提交；链接引用是否改写将在转存完成后选择"
      >
        <template #icon>
          <RiFolderTransferLine />
        </template>
        <template #actions>
          <div class="flex flex-wrap items-center gap-2">
            <VButton
              size="sm"
              variant="outline"
              data-testid="back-to-list"
              @click="goBackToList"
            >
              <template #icon>
                <RiArrowLeftLine />
              </template>
              返回任务列表
            </VButton>
          </div>
        </template>
      </VPageHeader>
    </template>

    <div class="sm-page py-4">
      <div class="sm-content">
        <VCard>
          <StepNav
            :steps="STEPS"
            :current="step"
            :max-reached="maxStepReached"
            @select="selectStep"
          />
        </VCard>

        <div
          v-if="sourcePolicyName"
          class="sm-wizard-context"
          data-testid="wizard-context"
        >
          <span class="sm-wizard-context-item">
            <span class="sm-wizard-context-label">源策略</span>
            <span class="sm-wizard-context-value sm-mono">{{ sourcePolicyName }}</span>
          </span>
          <span class="sm-wizard-context-sep" aria-hidden="true">→</span>
          <span class="sm-wizard-context-item">
            <span class="sm-wizard-context-label">目标策略</span>
            <span v-if="targetPolicyName" class="sm-wizard-context-value sm-mono">
              {{ targetPolicyName }}
            </span>
            <span v-else class="sm-wizard-context-label">待选择</span>
          </span>
          <span class="sm-wizard-context-item">
            <span class="sm-wizard-context-label">已选附件</span>
            <span class="sm-wizard-context-value">{{ selectedNames.length }}</span>
          </span>
        </div>

        <VCard>
          <WizardStepAttachments
            v-if="step === 0"
            :policies="policies"
            :policies-loading="policiesLoading"
            :policies-error="policiesError"
            :source-policy-name="sourcePolicyName"
            :attachments="attachments"
            :total="attachmentsTotal"
            :page="attachmentsPage"
            :size="attachmentsSize"
            :loading="attachmentsLoading"
            :loaded="attachmentsLoaded"
            :reference-stats-loading="referenceStatsLoading"
            :reference-stats-error="referenceStatsError"
            :reference-stats-attempted="referenceStatsAttempted"
            :reference-stats-total="referenceStatsTotal"
            :error="attachmentsError"
            :keyword="keyword"
            :media-type="mediaType"
            :group-name="groupName"
            :groups="groups"
            :selected-names="selectedNames"
            :selected-total-size="selectedTotalSize"
            :selecting-all="selectingAll"
            @update:source-policy-name="handleSourceChange"
            @update:selected-names="onSelectionUpdate"
            @select-all-policy="handleSelectAllPolicy"
            @stats="handleReferenceStats"
            @search="handleSearch"
            @page-change="handleAttachmentsPageChange"
            @retry-policies="loadPolicies"
            @retry-attachments="retryAttachments"
          />

          <WizardStepTarget
            v-else-if="step === 1"
            :policies="policies"
            :source-policy-name="sourcePolicyName"
            :target-policy-name="targetPolicyName"
            @update:target-policy-name="onTargetUpdate"
          />

          <WizardStepPrecheck
            v-else-if="step === 2"
            :loading="precheckLoading"
            :error="precheckError"
            :result="precheckValid ? precheckResult : null"
            :accepted-names="acceptedNames"
            :selected-count="selectedNames.length"
            @update:accepted-names="onAcceptedUpdate"
            @retry="retryPrecheck"
          />

          <WizardStepPreview
            v-else
            :loading="previewLoading"
            :error="previewError"
            :result="previewValid ? previewResult : null"
            :submit-error="submitErrorView"
            @retry="retryPreview"
          />

          <div class="sm-wizard-footer mt-4">
            <div class="flex min-w-0 flex-wrap items-center gap-2">
              <VButton
                v-if="step > 0"
                size="sm"
                variant="outline"
                data-testid="wizard-prev"
                @click="prevStep"
              >
                <template #icon>
                  <RiArrowLeftLine />
                </template>
                上一步
              </VButton>
              <span
                v-if="step === 3"
                class="text-xs text-foreground-secondary"
                data-testid="submit-hint"
              >
                {{ submitHint }}
              </span>
              <span
                v-else-if="step === 0 && !sourcePolicyName"
                class="text-xs text-foreground-muted"
              >
                请先选择源存储策略并勾选至少一个附件
              </span>
              <span
                v-else-if="step === 0 && selectedNames.length === 0"
                class="text-xs text-foreground-muted"
              >
                请至少勾选一个要转存的附件
              </span>
              <span
                v-else-if="step === 1 && !targetPolicyName"
                class="text-xs text-foreground-muted"
              >
                请选择目标存储策略（不能与源策略相同）
              </span>
              <span
                v-else-if="step === 2 && precheckValid && acceptedNames.length === 0"
                class="text-xs text-foreground-muted"
              >
                请至少勾选一个可转存附件
              </span>
            </div>

            <div class="flex flex-wrap items-center gap-2">
              <template v-if="step < 3">
                <VButton
                  color="primary"
                  size="sm"
                  :disabled="!canGoNext"
                  data-testid="wizard-next"
                  @click="nextStep"
                >
                  {{ nextLabel }}
                  <RiArrowRightLine class="ml-1 inline-block h-3.5 w-3.5" aria-hidden="true" />
                </VButton>
              </template>
              <template v-else>
                <VButton
                  size="sm"
                  variant="outline"
                  :disabled="previewLoading || submitting"
                  data-testid="preview-recompute"
                  @click="loadPreview"
                >
                  重新计算影响面
                </VButton>
                <VButton
                  color="primary"
                  size="sm"
                  :disabled="!canSubmit"
                  :loading="submitting"
                  data-testid="submit-job"
                  @click="submitJob"
                >
                  提交迁移任务
                </VButton>
              </template>
            </div>
          </div>
        </VCard>
      </div>
    </div>
  </VPageShell>
</template>
