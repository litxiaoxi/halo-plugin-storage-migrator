<script setup lang="ts">
import {
  Toast,
  VButton,
  VDescription,
  VDescriptionItem,
  VModal,
  VSegmentedControl,
  VSpace,
  type SegmentedControlOption,
} from "@halo-dev/components";
import { computed, ref } from "vue";
import type { AttachmentSummary } from "@/api/types";
import { formatBytes, formatDateTime } from "@/utils/format";

type PreviewSize = "original" | "XL" | "L" | "M" | "S";

const SIZE_ORDER: Record<string, number> = { XL: 4, L: 3, M: 2, S: 1 };
const THUMBNAIL_WIDTH_MAP: Record<string, number> = {
  XL: 1600,
  L: 1024,
  M: 512,
  S: 256,
};

const props = defineProps<{
  item: AttachmentSummary;
  policyDisplayName?: string;
  groupDisplayName?: string;
}>();

const emit = defineEmits<{
  (e: "close"): void;
}>();

const mediaType = computed(() => props.item.mediaType || "");
const isImage = computed(() => mediaType.value.startsWith("image/"));
const isVideo = computed(() => mediaType.value.startsWith("video/"));
const isAudio = computed(() => mediaType.value.startsWith("audio/"));

const previewItems = computed<{ id: PreviewSize; label: string; url?: string }[]>(() => {
  const original = {
    id: "original" as PreviewSize,
    label: "原始",
    url: props.item.permalink,
  };
  if (!isImage.value) {
    return [original];
  }
  const thumbs = Object.entries(props.item.thumbnails || {})
    .sort(([a], [b]) => (SIZE_ORDER[b] || 0) - (SIZE_ORDER[a] || 0))
    .map(([size, url]) => ({
      id: size as PreviewSize,
      label: `${THUMBNAIL_WIDTH_MAP[size] ?? size}w`,
      url,
    }));
  return [original, ...thumbs];
});

const activePreview = ref<PreviewSize>("original");
const activePreviewUrl = computed(
  () => previewItems.value.find((entry) => entry.id === activePreview.value)?.url
);
const previewSizeOptions = computed<SegmentedControlOption<PreviewSize>[]>(() =>
  previewItems.value.map((entry) => ({ value: entry.id, label: entry.label }))
);

const isLocalPermalink = computed(() => props.item.permalink?.startsWith("/"));
const permalinkMode = ref<"relative" | "absolute">("relative");
const permalinkModeOptions: SegmentedControlOption<"relative" | "absolute">[] = [
  { value: "relative", label: "相对路径" },
  { value: "absolute", label: "完整路径" },
];

const permalink = computed(() => {
  const value = props.item.permalink || "";
  if (!isLocalPermalink.value || permalinkMode.value === "relative") {
    return value;
  }
  return new URL(value, window.location.origin).href;
});

const displayName = computed(() => props.item.displayName || props.item.name);

const htmlText = computed(() => {
  if (isImage.value) {
    return `<img src="${permalink.value}" alt="${displayName.value}" />`;
  }
  if (isVideo.value) {
    return `<video src="${permalink.value}" controls></video>`;
  }
  if (isAudio.value) {
    return `<audio src="${permalink.value}" controls></audio>`;
  }
  return `<a href="${permalink.value}">${displayName.value}</a>`;
});

const markdownText = computed(() =>
  isImage.value
    ? `![${displayName.value}](${permalink.value})`
    : `[${displayName.value}](${permalink.value})`
);

const formats = computed(() => [
  { key: "url" as const, label: "URL", value: permalink.value },
  { key: "html" as const, label: "HTML", value: htmlText.value },
  { key: "markdown" as const, label: "Markdown", value: markdownText.value },
]);

async function handleCopy(_format: "url" | "html" | "markdown", value: string) {
  try {
    await navigator.clipboard?.writeText(value);
  } catch {
    // Clipboard may be unavailable in non-secure contexts; keep the dialog usable.
  }
  Toast.success("复制成功");
}
</script>

<template>
  <VModal
    :title="`附件：${displayName}`"
    :width="1200"
    :mount-to-body="true"
    :layer-closable="true"
    height="calc(100vh - 20px)"
    :body-class="['!p-0']"
    data-testid="attachment-detail-modal"
    @close="emit('close')"
  >
    <div>
      <div class="bg-surface overflow-hidden">
        <VDescription>
          <VDescriptionItem label="预览">
            <div v-if="isImage" class="lg:w-3/5">
              <VSegmentedControl
                v-model="activePreview"
                aria-label="预览"
                :options="previewSizeOptions"
                size="md"
              />
              <div class="mt-3">
                <a
                  v-if="activePreviewUrl"
                  class="block"
                  target="_blank"
                  rel="noopener noreferrer"
                  :href="activePreviewUrl"
                >
                  <img :src="activePreviewUrl" class="max-w-full rounded" alt="" />
                </a>
                <span v-else class="text-danger">加载异常</span>
              </div>
            </div>
            <div v-else-if="isVideo">
              <video
                :src="item.permalink"
                controls
                class="sm-attachment-preview-video rounded"
              >
                当前浏览器不支持该视频播放
              </video>
            </div>
            <div v-else-if="isAudio">
              <audio :src="item.permalink" controls>
                当前浏览器不支持该音频播放
              </audio>
            </div>
            <span v-else>此文件不支持预览</span>
          </VDescriptionItem>
          <VDescriptionItem
            label="存储策略"
            :content="policyDisplayName || item.policyName"
          />
          <VDescriptionItem
            label="所在分组"
            :content="groupDisplayName || '未分组'"
          />
          <VDescriptionItem label="附件名称" :content="displayName" />
          <VDescriptionItem label="文件类型" :content="item.mediaType" />
          <VDescriptionItem label="文件大小" :content="formatBytes(item.size)" />
          <VDescriptionItem label="上传者" :content="item.ownerName" />
          <VDescriptionItem label="上传时间" :content="formatDateTime(item.creationTimestamp)" />
          <VDescriptionItem label="链接">
            <div class="lg:w-3/5">
              <VSegmentedControl
                v-if="isLocalPermalink"
                v-model="permalinkMode"
                aria-label="链接"
                :options="permalinkModeOptions"
                size="md"
              />
              <ul class="mt-3 flex flex-col space-y-2">
                <li v-for="format in formats" :key="format.key">
                  <div
                    class="hover:border-primary flex w-full cursor-pointer items-center justify-between space-x-3 rounded border p-3"
                  >
                    <div class="flex flex-1 flex-col space-y-2 text-xs text-foreground">
                      <span class="font-semibold">{{ format.label }}</span>
                      <span class="break-all">{{ format.value }}</span>
                    </div>
                    <div>
                      <VButton size="sm" @click="handleCopy(format.key, format.value)">
                        复制
                      </VButton>
                    </div>
                  </div>
                </li>
              </ul>
            </div>
          </VDescriptionItem>
        </VDescription>
      </div>
    </div>

    <template #footer>
      <VSpace>
        <VButton color="neutral" @click="emit('close')">关闭（Esc）</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
