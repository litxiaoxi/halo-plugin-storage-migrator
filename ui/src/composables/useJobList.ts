import { ref, type Ref } from "vue";
import { normalizeApiError, type MigrationApiError } from "@/api/errors";
import type { ListResult } from "@/api/types";

interface UseJobListOptions<T> {
  jobName: Ref<string>;
  loader: (name: string, page: number, size: number) => Promise<ListResult<T>>;
  errorMessage: string;
}

/**
 * Server-paginated list bound to a migration job. Guards against stale
 * responses when the route job changes while a request is in flight.
 */
export function useJobList<T>(options: UseJobListOptions<T>) {
  const data = ref<ListResult<T> | null>(null) as Ref<ListResult<T> | null>;
  const page = ref(1);
  const size = ref(10);
  const loading = ref(false);
  const error = ref<MigrationApiError | null>(null);
  let seq = 0;

  async function fetch(): Promise<void> {
    const name = options.jobName.value;
    if (!name) return;
    const currentSeq = ++seq;
    const currentPage = page.value;
    const currentSize = size.value;
    if (!data.value) loading.value = true;
    try {
      const result = await options.loader(name, currentPage, currentSize);
      if (currentSeq !== seq || name !== options.jobName.value) return;
      if (!result || !Array.isArray(result.items)) {
        throw new Error("invalid list response");
      }
      data.value = result;
      error.value = null;
    } catch (raw) {
      if (currentSeq !== seq || name !== options.jobName.value) return;
      error.value = normalizeApiError(raw, options.errorMessage);
    } finally {
      if (currentSeq === seq) loading.value = false;
    }
  }

  function changePage(value: { page: number; size: number }) {
    page.value = value.page;
    size.value = value.size;
    // Drop the previous page so a failed request never leaves a mismatched
    // page indicator and stale rows on screen.
    data.value = null;
    error.value = null;
    loading.value = true;
    void fetch();
  }

  function clear() {
    seq += 1;
    data.value = null;
    error.value = null;
    loading.value = false;
  }

  function reset() {
    clear();
    page.value = 1;
    size.value = 10;
  }

  return { data, page, size, loading, error, fetch, changePage, clear, reset };
}
