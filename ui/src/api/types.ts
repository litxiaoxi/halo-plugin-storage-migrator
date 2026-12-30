/**
 * UI-facing view types derived from the generated API models
 * (`src/api/generated`). Field names, enum values and request/response
 * shapes come from the OpenAPI spec; `WithRequired` / `Override` only
 * restore the required fields, nested view types and nullable markers
 * relied on by the UI.
 */

import type * as Gen from "./generated";

type WithRequired<T, K extends keyof T> = T & { [P in K]-?: NonNullable<T[P]> };

type Override<T, O> = Omit<T, keyof O> & O;

export interface ListResult<T> {
  page: number;
  size: number;
  total: number;
  items: T[];
  first: boolean;
  last: boolean;
  hasNext: boolean;
  hasPrevious: boolean;
  totalPages: number;
}

export type JobPhase = Gen.JobDetailPhaseEnum;

export type OldAttachmentDisposition = Gen.JobDetailOldAttachmentDispositionEnum;

export type NewAttachmentDisposition = Gen.JobDetailNewAttachmentDispositionEnum;

export type ConflictAction = "OVERWRITE" | "SKIP";

export type PrecheckResult = Gen.PrecheckItemResultEnum;

export type UploadState = Gen.ItemDetailUploadStateEnum;

export type TargetCleanupState = Gen.ItemDetailTargetCleanupStateEnum;

export type OldAttachmentCleanupState = Gen.ItemDetailOldAttachmentCleanupStateEnum;

export type RewriteItemState = Gen.RewriteItemDetailStateEnum;

export type SourceCheckStatus = Gen.SourceCheckStatusEnum;

export type LockPurpose = Gen.LockInfoPurposeEnum;

export type VerifyStatus = Gen.ItemDetailVerifyStatusEnum;

export type PolicyRecheckState = Gen.PolicyRecheckStateEnum;

export type VerifyHealthCode = Gen.HealthCheckIssueCodeEnum;

export type HealthCheckWarningKind = Gen.HealthCheckWarningKindEnum;

export type RewriteConflictReason = Gen.RewriteConflictFieldViewReasonEnum;

export type ForceFinalizeTarget = Gen.ItemDetailForceFinalizeTargetEnum;

export type PolicyValidatorSource = "LOCAL_VALIDATOR" | "INFERRED" | "NONE";

/**
 * Migration status of an attachment relative to transfer jobs.
 * `unfinished` in list filters matches everything except `MIGRATED`.
 */
export type AttachmentMigrationStatus = Gen.AttachmentSummaryMigrationStatusEnum;

export type AttachmentStatusFilter =
  | "all"
  | "unfinished"
  | "not_migrated"
  | "in_progress"
  | "failed"
  | "migrated";

export type PolicyConstraints = Gen.PolicyConstraints;

export type PolicySummary = WithRequired<
  Gen.PolicySummary,
  "name" | "displayName" | "templateName" | "validatorSource" | "hasRestrictions"
>;

export type PolicyListResponse = Override<
  WithRequired<Gen.PolicyListResponse, "items">,
  { items: PolicySummary[] }
>;

export type ModelRecordCount = WithRequired<Gen.ModelRecordCount, "kind" | "recordCount">;

export type ReferenceStats = Override<
  WithRequired<Gen.ReferenceStats, "referencedRecordCount" | "byModel">,
  { byModel: ModelRecordCount[] }
>;

export type AttachmentMigrationStateView = Gen.AttachmentMigrationStateView;

export type AttachmentSummary = Override<
  WithRequired<Gen.AttachmentSummary, "name">,
  {
    referenceStats?: ReferenceStats;
    migrationState?: AttachmentMigrationStateView;
    migrationStatus?: AttachmentMigrationStatus;
  }
>;

export type AttachmentGroupSummary = WithRequired<Gen.AttachmentGroupSummary, "name">;

export type AttachmentGroupListResponse = Override<
  WithRequired<Gen.AttachmentGroupListResponse, "items">,
  { items: AttachmentGroupSummary[] }
>;

export interface AttachmentListParams {
  policy: string;
  keyword?: string;
  mediaType?: string;
  groupName?: string;
  status?: AttachmentStatusFilter | string;
  page?: number;
  size?: number;
}

export type NetworkSpeedSnapshot = WithRequired<
  Gen.NetworkSpeedSnapshot,
  "available" | "uploadBytesPerSecond" | "downloadBytesPerSecond"
>;

export type PrecheckReason = WithRequired<Gen.PrecheckReason, "code" | "message">;

export type PrecheckItem = Override<
  WithRequired<Gen.PrecheckItem, "attachmentName" | "result" | "reasons">,
  { result: PrecheckResult; reasons: PrecheckReason[] }
>;

export type SourceWarning = WithRequired<
  Gen.SourceWarning,
  "attachmentName" | "code" | "message"
>;

export type PrecheckSummary = WithRequired<Gen.PrecheckSummary, "compatible" | "incompatible">;

export type PrecheckRequest = WithRequired<
  Gen.PrecheckRequest,
  "sourcePolicyName" | "targetPolicyName" | "attachmentNames"
>;

export type PrecheckResponse = Override<
  WithRequired<
    Gen.PrecheckResponse,
    "sourcePolicyName" | "targetPolicyName" | "targetPolicy" | "items" | "sourceWarnings" | "summary"
  >,
  {
    targetPolicy: PolicySummary;
    items: PrecheckItem[];
    sourceWarnings: SourceWarning[];
    summary: PrecheckSummary;
  }
>;

export type PreviewOptions = Gen.PreviewOptions;

export type PreviewRequest = WithRequired<
  Gen.PreviewRequest,
  "sourcePolicyName" | "targetPolicyName" | "attachmentNames"
>;

export type PreviewField = WithRequired<
  Gen.PreviewField,
  "path" | "attachmentNames" | "estimatedReplacements"
>;

export type PreviewRecord = Override<
  WithRequired<Gen.PreviewRecord, "kind" | "name">,
  { fields?: PreviewField[] }
>;

export type PreviewSummary = Override<
  WithRequired<Gen.PreviewSummary, "affectedRecordCount" | "affectedModels">,
  { affectedModels: ModelRecordCount[] }
>;

export type AttachmentImpact = Override<
  WithRequired<
    Gen.AttachmentImpact,
    "attachmentName" | "referencedRecordCount" | "byModel" | "noReference"
  >,
  { byModel: ModelRecordCount[] }
>;

export type SameLineageLiveAttachmentView = Gen.SameLineageLiveAttachmentView;

export type ScanErrorView = WithRequired<Gen.ScanErrorView, "kind" | "name" | "message">;

export type PreviewResponse = Override<
  WithRequired<
    Gen.PreviewResponse,
    | "rewriteReferences"
    | "summary"
    | "records"
    | "attachments"
    | "sameLineageLiveAttachments"
    | "scanErrors"
  >,
  {
    summary: PreviewSummary;
    records: PreviewRecord[];
    attachments: AttachmentImpact[];
    sameLineageLiveAttachments: SameLineageLiveAttachmentView[];
    scanErrors: ScanErrorView[];
  }
>;

export type LockInfo = WithRequired<Gen.LockInfo, "purpose">;

export type JobOptions = Gen.JobOptions;

export type RewriteDecisionRequest = WithRequired<
  Gen.RewriteDecisionRequest,
  "rewriteReferences"
>;

export type JobCreateRequest = WithRequired<
  Gen.JobCreateRequest,
  "sourcePolicyName" | "targetPolicyName" | "attachmentNames"
>;

export type JobSummary = Override<
  WithRequired<
    Gen.JobSummary,
    | "name"
    | "phase"
    | "pauseRequested"
    | "attachmentCount"
    | "transferredCount"
    | "failedCount"
    | "abandonedCount"
    | "rewriteItemCount"
    | "rewrittenCount"
    | "failedRewriteItemCount"
    | "hasPendingCleanup"
    | "hasRetainedReferenced"
  >,
  {
    /** `null` while the post-transfer rewrite decision is pending. */
    rewriteReferences: boolean | null;
    oldAttachmentDisposition?: OldAttachmentDisposition | null;
    newAttachmentDisposition?: NewAttachmentDisposition | null;
  }
>;

export type ActiveJobResponse = Override<
  WithRequired<Gen.ActiveJobResponse, "active">,
  { lock?: LockInfo; job?: JobSummary }
>;

export type ErrorInfo = Gen.ErrorInfo;

export type SourceSnapshot = Gen.SourceSnapshot;

export type SourceCheck = WithRequired<Gen.SourceCheck, "status" | "changedFields">;

export type ItemDetail = Override<
  WithRequired<
    Gen.ItemDetail,
    | "name"
    | "attachmentName"
    | "uploadState"
    | "targetCleanupState"
    | "oldAttachmentCleanupState"
  >,
  {
    uploadState: UploadState;
    verifyStatus?: VerifyStatus;
    sourceSnapshot?: SourceSnapshot;
    sourceCheck?: SourceCheck;
    targetCleanupState: TargetCleanupState;
    oldAttachmentCleanupState: OldAttachmentCleanupState;
    forceFinalizeTarget?: ForceFinalizeTarget;
    error?: ErrorInfo;
  }
>;

export type RecordRef = WithRequired<Gen.RecordRef, "kind" | "name">;

export type RewriteFieldView = WithRequired<Gen.RewriteFieldView, "path">;

export type RewriteConflictFieldView = Override<
  WithRequired<Gen.RewriteConflictFieldView, "path" | "reason">,
  { reason: RewriteConflictReason }
>;

export type RewriteConflictView = Override<
  WithRequired<Gen.RewriteConflictView, "fields">,
  { fields: RewriteConflictFieldView[] }
>;

export type RewriteItemDetail = Override<
  WithRequired<Gen.RewriteItemDetail, "name" | "record" | "state">,
  {
    record: RecordRef;
    state: RewriteItemState;
    fields?: RewriteFieldView[];
    conflict?: RewriteConflictView;
    error?: ErrorInfo;
  }
>;

export type PolicyRecheck = Gen.PolicyRecheck;

export type TargetPolicySnapshot = Gen.TargetPolicySnapshot;

export type RollbackWarning = Override<
  WithRequired<Gen.RollbackWarning, "itemName" | "attachmentName" | "status" | "changedFields">,
  { status: SourceCheckStatus; changedFields: string[] }
>;

export type RollbackSourceCheckView = Override<
  WithRequired<
    Gen.RollbackSourceCheckView,
    "itemName" | "attachmentName" | "status" | "changedFields"
  >,
  { status: SourceCheckStatus; changedFields: string[] }
>;

export type ResidualReference = Override<
  WithRequired<Gen.ResidualReference, "record" | "fields">,
  { record: RecordRef; fields: string[] }
>;

export type OldAttachmentChange = Override<
  WithRequired<Gen.OldAttachmentChange, "itemName" | "attachmentName" | "status" | "changedFields">,
  { status: SourceCheckStatus; changedFields: string[] }
>;

export type CleanupPreview = Gen.CleanupPreview;

export type VerifyHealthIssue = Gen.HealthCheckIssue;

export type HealthCheckWarning = Override<
  WithRequired<Gen.HealthCheckWarning, "kind" | "message">,
  {
    kind: HealthCheckWarningKind;
    record?: RecordRef;
    changedFields?: string[];
    status?: SourceCheckStatus;
  }
>;

export type HealthCheckResult = Override<
  WithRequired<
    Gen.HealthCheckResult,
    | "passed"
    | "failures"
    | "unverifiable"
    | "warnings"
    | "residualReferences"
    | "oldAttachmentChanges"
    | "cleanupPreview"
  >,
  {
    failures: VerifyHealthIssue[];
    unverifiable: VerifyHealthIssue[];
    warnings: HealthCheckWarning[];
    residualReferences: ResidualReference[];
    oldAttachmentChanges: OldAttachmentChange[];
    cleanupPreview: CleanupPreview;
  }
>;

export interface HealthCheckProgress {
  available: boolean;
  running: boolean;
  jobName?: string;
  stage?: string;
  stageLabel?: string;
  processed: number;
  total: number;
  percent?: number | null;
  startedAt?: string;
  updatedAt?: string;
  completedAt?: string;
  error?: string;
}

export type JobDetail = Override<
  WithRequired<
    Gen.JobDetail,
    | "name"
    | "phase"
    | "pauseRequested"
    | "attachmentCount"
    | "transferredCount"
    | "failedCount"
    | "abandonedCount"
    | "rewriteItemCount"
    | "rewrittenCount"
    | "failedRewriteItemCount"
    | "hasPendingCleanup"
    | "hasRetainedReferenced"
    | "items"
    | "rewriteItems"
    | "sameLineageLiveAttachments"
  >,
  {
    rewriteReferences: boolean | null;
    oldAttachmentDisposition?: OldAttachmentDisposition | null;
    newAttachmentDisposition?: NewAttachmentDisposition | null;
    options?: JobOptions;
    policyRecheck?: PolicyRecheck;
    targetPolicySnapshot?: TargetPolicySnapshot;
    rollbackWarnings?: RollbackWarning[];
    abortedFromPhase?: JobPhase;
    cancelledFromPhase?: JobPhase;
    error?: ErrorInfo;
    lastHealthCheck?: HealthCheckResult;
    items: ItemDetail[];
    rewriteItems: RewriteItemDetail[];
    sameLineageLiveAttachments: SameLineageLiveAttachmentView[];
    activeLock?: LockInfo;
  }
>;

export interface JobDetailOptions {
  /** Defaults to true; false omits embedded list arrays for lightweight polling. */
  includeLists?: boolean;
}

export interface JobListParams {
  page?: number;
  size?: number;
}

export interface JobItemListParams {
  page?: number;
  size?: number;
  state?: UploadState | string;
}

export interface JobRewriteItemListParams {
  page?: number;
  size?: number;
  state?: RewriteItemState | string;
}

export type ProgressItemCounts = Gen.ItemCounts;

export type ProgressBytes = Gen.Bytes;

export type ProgressActiveItem = Override<
  WithRequired<Gen.ActiveItem, "itemName" | "state">,
  { state: UploadState }
>;

export type ProgressSnapshot = Override<
  WithRequired<Gen.ProgressSnapshot, "available">,
  {
    phase?: JobPhase;
    items?: ProgressItemCounts;
    bytes?: ProgressBytes;
    activeItems?: ProgressActiveItem[];
  }
>;

export type RollbackWarningsResult = Override<
  WithRequired<Gen.RollbackWarningsResult, "warnings" | "sourceChecks">,
  { warnings: RollbackWarning[]; sourceChecks: RollbackSourceCheckView[] }
>;

export type RetryRequest = Gen.RetryRequest;

export type AbandonRequest = Gen.AbandonRequest;

export type CancelRequest = Gen.CancelRequest;

export type ConfirmRequest = Gen.ConfirmRequest;

export type CleanupRetryRequest = Gen.CleanupRetryRequest;

export type ForceFinalizeRequest = Gen.ForceFinalizeRequest;

export type ForceAbortRequest = Gen.ForceAbortRequest;

export type RollbackResolveRequest = WithRequired<
  Gen.RollbackResolveRequest,
  "rewriteItemName" | "action"
>;

export type RollbackDispositionRequest = WithRequired<
  Gen.RollbackDispositionRequest,
  "newAttachmentDisposition"
>;

export type RewriteItemRollbackRequest = Gen.RewriteItemRollbackRequest;

export interface ApiErrorBody {
  code: string;
  message: string;
  details?: Record<string, unknown>;
}

// ------------------------------------------------------- batched analysis
export interface SelectionView {
  id: string;
  sourcePolicyName: string;
  targetPolicyName: string;
  total: number;
  partCount: number;
  finalized: boolean;
  createdAt?: string;
}

export interface AnalysisView {
  id: string;
  type: "PRECHECK" | "PREVIEW";
  status: "PENDING" | "RUNNING" | "FINALIZING" | "COMPLETED" | "FAILED" | "CANCELLED";
  sourcePolicyName: string;
  targetPolicyName: string;
  selectionId: string;
  compatibleSelectionId?: string;
  total: number;
  processed: number;
  attempts: number;
  error?: string;
  createdAt?: string;
  updatedAt?: string;
  precheck?: { pageCount: number; total: number };
  records?: { pageCount: number; total: number };
  impacts?: { pageCount: number; total: number };
  errors?: { pageCount: number; total: number };
}

export interface PrecheckPage {
  page: number;
  size: number;
  pageCount: number;
  total: number;
  complete: boolean;
  items: PrecheckItem[];
  warnings: SourceWarning[];
  targetPolicy?: PolicySummary;
  summaryCompatible?: string;
  summaryIncompatible?: string;
}

export interface PreviewRecordPage {
  page: number;
  size: number;
  pageCount: number;
  total: number;
  complete: boolean;
  records: PreviewRecord[];
}

export interface ImpactPage {
  page: number;
  size: number;
  pageCount: number;
  total: number;
  items: AttachmentImpact[];
}

export interface PreviewErrorPage {
  page: number;
  size: number;
  pageCount: number;
  total: number;
  items: ScanErrorView[];
}

export interface PreviewFinal {
  summary: PreviewSummary;
  sameLineage: SameLineageLiveAttachmentView[];
  errorCount: number;
}
