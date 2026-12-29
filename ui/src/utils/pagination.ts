import { computed, ref, watch, type ComputedRef } from "vue";
import type { ListResult } from "@/api/types";

export const DEFAULT_PAGE_SIZE_OPTIONS = [10, 20, 50, 100];

export function slicePage<T>(items: T[], page: number, size: number): T[] {
  const safePage = Math.max(1, page);
  const safeSize = Math.max(1, size);
  const start = (safePage - 1) * safeSize;
  return items.slice(start, start + safeSize);
}

export function sliceResult<T>(items: T[], page: number, size: number): ListResult<T> {
  const total = items.length;
  const totalPages = size > 0 ? Math.ceil(total / size) : 0;
  const safePage = Math.max(1, page);
  return {
    page: safePage,
    size,
    total,
    items: slicePage(items, safePage, size),
    first: safePage <= 1,
    last: safePage >= Math.max(1, totalPages),
    hasNext: safePage < totalPages,
    hasPrevious: safePage > 1,
    totalPages,
  };
}

/**
 * Client-side pagination for lists that are already loaded in full
 * (precheck/preview results, modal detail lists, etc.).
 */
export function useClientPagination<T>(
  items: ComputedRef<T[]>,
  defaultSize = 10,
  sizeOptions: number[] = DEFAULT_PAGE_SIZE_OPTIONS
) {
  const page = ref(1);
  const size = ref(defaultSize);
  const total = computed(() => items.value.length);
  const pagedItems = computed(() => slicePage(items.value, page.value, size.value));
  const totalPages = computed(() =>
    total.value > 0 ? Math.ceil(total.value / size.value) : 0
  );

  watch(totalPages, (pages) => {
    if (pages > 0 && page.value > pages) {
      page.value = pages;
    } else if (pages === 0 && page.value !== 1) {
      page.value = 1;
    }
  });

  function onPageChange(value: { page: number; size: number }) {
    size.value = Math.max(1, value.size);
    page.value = Math.max(1, value.page);
  }

  function reset() {
    page.value = 1;
  }

  return {
    page,
    size,
    sizeOptions,
    total,
    totalPages,
    pagedItems,
    onPageChange,
    reset,
  };
}
