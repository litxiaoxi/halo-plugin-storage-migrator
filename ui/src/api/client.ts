import { axiosInstance } from "@halo-dev/api-client";
import type { AxiosInstance, AxiosResponse } from "axios";
import { normalizeApiError } from "./errors";
import { StorageMigratorV1alpha1ConsoleApi } from "./generated";
import type {
  AbandonRequest,
  ActiveJobResponse,
  AttachmentGroupListResponse,
  AttachmentListParams,
  AttachmentSummary,
  CancelRequest,
  CleanupRetryRequest,
  ConfirmRequest,
  ForceAbortRequest,
  ForceFinalizeRequest,
  HealthCheckProgress,
  HealthCheckResult,
  ItemDetail,
  JobCreateRequest,
  JobDetail,
  JobDetailOptions,
  JobItemListParams,
  JobListParams,
  JobRewriteItemListParams,
  JobSummary,
  ListResult,
  NetworkSpeedSnapshot,
  PolicyListResponse,
  PrecheckRequest,
  PrecheckResponse,
  PreviewRequest,
  PreviewResponse,
  ProgressSnapshot,
  ReferenceStats,
  RetryRequest,
  RewriteDecisionRequest,
  RewriteItemDetail,
  RewriteItemRollbackRequest,
  RollbackDispositionRequest,
  RollbackResolveRequest,
  RollbackWarningsResult,
  AnalysisView,
  SelectionView,
  PrecheckPage,
  PreviewRecordPage,
  ImpactPage,
  PreviewErrorPage,
  PreviewFinal,
} from "./types";

/** Console API prefix of the storage-migrator plugin. */
export const STORAGE_MIGRATOR_API_PREFIX =
  "/apis/console.api.storage-migrator.litx.cn/v1alpha1";

/**
 * Executes a generated API request and normalizes every failure to
 * `MigrationApiError`. Response payloads are cast at the JSON boundary to the
 * UI view types derived from the same generated models.
 */
function unwrap<T>(request: () => Promise<AxiosResponse<unknown>>): Promise<T> {
  return request()
    .then((response) => response.data as T)
    .catch((error) => {
      throw normalizeApiError(error);
    });
}

/**
 * Creates a typed API client backed by the generated OpenAPI client.
 *
 * Authentication relies on the shared Halo Console axios instance
 * (`withCredentials` session cookie + `X-Requested-With`), so both console
 * sessions and Personal Access Tokens established by the host work.
 */
export function generateApiClient(instance: AxiosInstance = axiosInstance) {
  // Empty basePath keeps the generated paths relative to the current origin.
  const api = new StorageMigratorV1alpha1ConsoleApi(undefined, "", instance);

  return {
    // ------------------------------------------------------------ policies
    listPolicies(): Promise<PolicyListResponse> {
      return unwrap(() => api.listStoragePolicies());
    },

    listAttachments(params: AttachmentListParams): Promise<ListResult<AttachmentSummary>> {
      return unwrap(() => api.listStorageAttachments({ ...params }));
    },

    attachmentReferenceStats(body: {
      attachmentNames: string[];
      refresh?: boolean;
    }): Promise<Record<string, ReferenceStats>> {
      return unwrap(() =>
        api.getAttachmentReferenceStats({ attachmentReferenceStatsRequest: body })
      );
    },

    listAttachmentGroups(): Promise<AttachmentGroupListResponse> {
      return unwrap(() => api.listAttachmentGroups());
    },

    getNetworkSpeed(): Promise<NetworkSpeedSnapshot> {
      return unwrap(() => api.getNetworkSpeed());
    },

    // --------------------------------------------------- batched analyses
    createSelection(body: {
      sourcePolicyName: string;
      targetPolicyName: string;
    }): Promise<SelectionView> {
      return unwrap(() =>
        instance.request({
          method: "post",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/selections`,
          data: body,
        })
      );
    },

    appendSelectionNames(name: string, names: string[]): Promise<SelectionView> {
      return unwrap(() =>
        instance.request({
          method: "post",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/selections/${encodeURIComponent(name)}/names`,
          data: { names },
        })
      );
    },

    finalizeSelection(name: string): Promise<SelectionView> {
      return unwrap(() =>
        instance.request({
          method: "post",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/selections/${encodeURIComponent(name)}/finalize`,
        })
      );
    },

    createAnalysis(body: {
      type: "PRECHECK" | "PREVIEW";
      selectionId: string;
    }): Promise<AnalysisView> {
      return unwrap(() =>
        instance.request({
          method: "post",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/analyses`,
          data: body,
        })
      );
    },

    getAnalysis(name: string): Promise<AnalysisView> {
      return unwrap(() =>
        instance.request({
          method: "get",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/analyses/${encodeURIComponent(name)}`,
        })
      );
    },

    cancelAnalysis(name: string): Promise<AnalysisView> {
      return unwrap(() =>
        instance.request({
          method: "post",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/analyses/${encodeURIComponent(name)}/cancel`,
        })
      );
    },

    retryAnalysis(name: string): Promise<AnalysisView> {
      return unwrap(() =>
        instance.request({
          method: "post",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/analyses/${encodeURIComponent(name)}/retry`,
        })
      );
    },

    getPrecheckPage(name: string, page: number): Promise<PrecheckPage> {
      return unwrap(() =>
        instance.request({
          method: "get",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/analyses/${encodeURIComponent(name)}/precheck`,
          params: { page },
        })
      );
    },

    getPreviewRecordPage(name: string, page: number): Promise<PreviewRecordPage> {
      return unwrap(() =>
        instance.request({
          method: "get",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/analyses/${encodeURIComponent(name)}/records`,
          params: { page },
        })
      );
    },

    getImpactPage(name: string, page: number): Promise<ImpactPage> {
      return unwrap(() =>
        instance.request({
          method: "get",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/analyses/${encodeURIComponent(name)}/impacts`,
          params: { page },
        })
      );
    },

    getPreviewErrorPage(name: string, page: number): Promise<PreviewErrorPage> {
      return unwrap(() =>
        instance.request({
          method: "get",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/analyses/${encodeURIComponent(name)}/errors`,
          params: { page },
        })
      );
    },

    getPreviewSummary(name: string): Promise<PreviewFinal> {
      return unwrap(() =>
        instance.request({
          method: "get",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/analyses/${encodeURIComponent(name)}/summary`,
        })
      );
    },

    // ------------------------------------------------------------ precheck
    precheck(body: PrecheckRequest): Promise<PrecheckResponse> {
      return unwrap(() => api.precheckMigration({ precheckRequest: body }));
    },

    preview(body: PreviewRequest): Promise<PreviewResponse> {
      return unwrap(() => api.previewMigration({ previewRequest: body }));
    },

    // ------------------------------------------------------------ jobs
    activeJob(): Promise<ActiveJobResponse> {
      return unwrap(() => api.getActiveJob());
    },

    createJob(body: JobCreateRequest): Promise<JobDetail> {
      return unwrap(() => api.createMigrationJob({ jobCreateRequest: body }));
    },

    listJobs(params: JobListParams = {}): Promise<ListResult<JobSummary>> {
      return unwrap(() => api.listMigrationJobs(params));
    },

    getJob(name: string, options: JobDetailOptions = {}): Promise<JobDetail> {
      return unwrap(() =>
        api.getMigrationJob({ name, ...(options.includeLists !== undefined
          ? { includeLists: options.includeLists } : {}) })
      );
    },

    listJobItems(
      name: string,
      params: JobItemListParams = {}
    ): Promise<ListResult<ItemDetail>> {
      return unwrap(() => api.listJobItems({ name, ...params }));
    },

    listJobRewriteItems(
      name: string,
      params: JobRewriteItemListParams = {}
    ): Promise<ListResult<RewriteItemDetail>> {
      return unwrap(() => api.listJobRewriteItems({ name, ...params }));
    },

    getProgress(name: string): Promise<ProgressSnapshot> {
      return unwrap(() => api.getJobProgress({ name }));
    },

    pauseJob(name: string): Promise<JobDetail> {
      return unwrap(() => api.pauseJob({ name }));
    },

    resumeJob(name: string): Promise<JobDetail> {
      return unwrap(() => api.resumeJob({ name }));
    },

    retryJob(name: string, body: RetryRequest = {}): Promise<JobDetail> {
      return unwrap(() => api.retryJob({ name, retryRequest: body }));
    },

    abandonJob(name: string, body: AbandonRequest = {}): Promise<JobDetail> {
      return unwrap(() => api.abandonJob({ name, abandonRequest: body }));
    },

    cancelJob(name: string, body: CancelRequest): Promise<JobDetail> {
      return unwrap(() => api.cancelJob({ name, cancelRequest: body }));
    },

    rewriteDecision(name: string, body: RewriteDecisionRequest): Promise<JobDetail> {
      return unwrap(() => api.decideRewrite({ name, rewriteDecisionRequest: body }));
    },

    excludeRewriteItem(name: string, rewriteItemName: string): Promise<JobDetail> {
      return unwrap(() => api.excludeRewriteItem({ name, rewriteItemName }));
    },

    rollbackRewriteItem(
      name: string,
      rewriteItemName: string,
      body: RewriteItemRollbackRequest = {}
    ): Promise<RewriteItemDetail> {
      return unwrap(() =>
        api.rollbackRewriteItem({ name, rewriteItemName, rewriteItemRollbackRequest: body })
      );
    },

    getRollbackWarnings(name: string): Promise<RollbackWarningsResult> {
      return unwrap(() => api.getRollbackWarnings({ name }));
    },

    rollbackJob(name: string): Promise<JobDetail> {
      return unwrap(() => api.rollbackJob({ name }));
    },

    rollbackResolve(name: string, body: RollbackResolveRequest): Promise<JobDetail> {
      return unwrap(() => api.resolveRollbackConflict({ name, rollbackResolveRequest: body }));
    },

    rollbackDisposition(
      name: string,
      body: RollbackDispositionRequest
    ): Promise<JobDetail> {
      return unwrap(() => api.setRollbackDisposition({ name, rollbackDispositionRequest: body }));
    },

    healthCheck(name: string): Promise<HealthCheckResult> {
      return unwrap(() => api.healthCheckJob({ name }));
    },

    healthCheckProgress(name: string): Promise<HealthCheckProgress> {
      return unwrap(() =>
        instance.request({
          method: "get",
          url: `${STORAGE_MIGRATOR_API_PREFIX}/jobs/${encodeURIComponent(
            name
          )}/health-check/progress`,
        })
      );
    },

    confirmJob(name: string, body: ConfirmRequest): Promise<JobDetail> {
      return unwrap(() => api.confirmJob({ name, confirmRequest: body }));
    },

    cleanupRetry(name: string, body: CleanupRetryRequest = {}): Promise<JobDetail> {
      return unwrap(() => api.cleanupRetryJob({ name, cleanupRetryRequest: body }));
    },

    forceFinalizeCleanupItem(
      name: string,
      itemName: string,
      body: ForceFinalizeRequest
    ): Promise<JobDetail> {
      return unwrap(() =>
        api.forceFinalizeCleanupItem({ name, itemName, forceFinalizeRequest: body })
      );
    },

    forceAbortJob(name: string, body: ForceAbortRequest): Promise<JobDetail> {
      return unwrap(() => api.forceAbortJob({ name, forceAbortRequest: body }));
    },
  };
}

export type StorageMigratorApiClient = ReturnType<typeof generateApiClient>;

/** Shared client bound to the Halo Console axios instance. */
export const storageMigratorApi = generateApiClient(axiosInstance);
