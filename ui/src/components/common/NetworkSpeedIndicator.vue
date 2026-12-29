<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import RiArrowDownLine from "~icons/ri/arrow-down-line";
import RiArrowUpLine from "~icons/ri/arrow-up-line";
import { storageMigratorApi } from "@/api/client";
import type { NetworkSpeedSnapshot } from "@/api/types";
import { formatSpeed } from "@/utils/detail";

const POLL_INTERVAL_MS = 1000;

const snapshot = ref<NetworkSpeedSnapshot | null>(null);
let timer: ReturnType<typeof setTimeout> | undefined;
let disposed = false;

const available = computed(() => snapshot.value?.available === true);

const uploadText = computed(() =>
  available.value ? formatSpeed(snapshot.value?.uploadBytesPerSecond) : "—"
);

const downloadText = computed(() =>
  available.value ? formatSpeed(snapshot.value?.downloadBytesPerSecond) : "—"
);

async function refresh() {
  try {
    snapshot.value = await storageMigratorApi.getNetworkSpeed();
  } catch {
    snapshot.value = {
      available: false,
      uploadBytesPerSecond: 0,
      downloadBytesPerSecond: 0,
    };
  }
}

async function poll() {
  await refresh();
  if (!disposed) {
    timer = setTimeout(poll, POLL_INTERVAL_MS);
  }
}

onMounted(() => {
  void poll();
});

onBeforeUnmount(() => {
  disposed = true;
  if (timer) {
    clearTimeout(timer);
  }
});
</script>

<template>
  <div
    class="sm-net-speed"
    data-testid="network-speed"
    aria-label="Halo 主机当前实时网络速度"
    title="Halo 主机当前实时网络速度（约每秒刷新）"
  >
    <span class="sm-net-speed-item" data-testid="network-speed-upload">
      <RiArrowUpLine class="sm-net-speed-icon sm-net-speed-icon--up" aria-hidden="true" />
      <span class="sm-net-speed-label">上行</span>
      <span class="sm-net-speed-value">{{ uploadText }}</span>
    </span>
    <span class="sm-net-speed-divider" aria-hidden="true"></span>
    <span class="sm-net-speed-item" data-testid="network-speed-download">
      <RiArrowDownLine class="sm-net-speed-icon sm-net-speed-icon--down" aria-hidden="true" />
      <span class="sm-net-speed-label">下行</span>
      <span class="sm-net-speed-value">{{ downloadText }}</span>
    </span>
  </div>
</template>
