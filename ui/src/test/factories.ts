import type {
  ActiveJobResponse,
  AttachmentSummary,
  JobDetail,
  JobSummary,
  PolicySummary,
  PrecheckResponse,
  PreviewResponse,
} from "@/api/types";

export function policy(overrides: Partial<PolicySummary> = {}): PolicySummary {
  return {
    name: "local-policy",
    displayName: "本地存储",
    templateName: "local",
    configMapName: "local-policy-config",
    validatorSource: "LOCAL_VALIDATOR",
    hasRestrictions: true,
    constraints: {
      maxFileSize: 10485760,
      allowedFileTypes: ["IMAGE"],
    },
    ...overrides,
  };
}

export function attachment(
  name: string,
  overrides: Partial<AttachmentSummary> = {}
): AttachmentSummary {
  return {
    name,
    displayName: `${name}.png`,
    policyName: "local-policy",
    mediaType: "image/png",
    size: 102400,
    tags: ["blog"],
    permalink: `/upload/${name}.png`,
    creationTimestamp: "2026-12-25T10:00:00Z",
    referenceStats: {
      referencedRecordCount: 2,
      byModel: [{ group: "content.halo.run", version: "v1alpha1", kind: "Post", recordCount: 2 }],
    },
    ...overrides,
  };
}

export function job(name: string, overrides: Partial<JobSummary> = {}): JobSummary {
  return {
    name,
    phase: "COMPLETED",
    sourcePolicyName: "local-policy",
    targetPolicyName: "cdn-policy",
    rewriteReferences: true,
    pauseRequested: false,
    attachmentCount: 2,
    transferredCount: 2,
    failedCount: 0,
    abandonedCount: 0,
    rewriteItemCount: 1,
    rewrittenCount: 1,
    failedRewriteItemCount: 0,
    totalBytes: 204800,
    transferredBytes: 204800,
    oldAttachmentDisposition: null,
    newAttachmentDisposition: null,
    hasPendingCleanup: false,
    hasRetainedReferenced: false,
    createdBy: "admin",
    creationTimestamp: "2026-12-25T10:00:00Z",
    startedAt: "2026-12-25T10:00:02Z",
    finishedAt: "2026-12-25T10:05:00Z",
    lastProgressAt: "2026-12-25T10:01:30Z",
    ...overrides,
  };
}

export function jobDetail(name: string, overrides: Partial<JobDetail> = {}): JobDetail {
  return {
    ...job(name),
    items: [],
    rewriteItems: [],
    sameLineageLiveAttachments: [],
    ...overrides,
  };
}

export function inactiveJob(): ActiveJobResponse {
  return { active: false };
}

export function precheckResponse(overrides: Partial<PrecheckResponse> = {}): PrecheckResponse {
  const target = policy({
    name: "cdn-policy",
    displayName: "对象存储",
    templateName: "s3",
    configMapName: "cdn-policy-config",
    validatorSource: "INFERRED",
    hasRestrictions: true,
    constraints: { maxFileSize: 1048576, allowedFileTypes: ["IMAGE"] },
  });
  return {
    sourcePolicyName: "local-policy",
    targetPolicyName: "cdn-policy",
    checkedAt: "2026-12-25T10:30:00Z",
    targetPolicy: target,
    items: [
      {
        attachmentName: "att-1",
        displayName: "att-1.png",
        result: "COMPATIBLE",
        reasons: [],
      },
      {
        attachmentName: "att-2",
        displayName: "att-2.png",
        result: "COMPATIBLE",
        reasons: [],
      },
    ],
    sourceWarnings: [],
    summary: { compatible: 2, incompatible: 0 },
    ...overrides,
  };
}

export function previewResponse(overrides: Partial<PreviewResponse> = {}): PreviewResponse {
  return {
    computedAt: "2026-12-25T10:31:00Z",
    rewriteReferences: true,
    summary: {
      affectedRecordCount: 2,
      affectedModels: [
        { group: "content.halo.run", version: "v1alpha1", kind: "Post", recordCount: 1 },
        { group: "", version: "v1alpha1", kind: "ConfigMap", recordCount: 1 },
      ],
      estimatedReplacements: 3,
    },
    records: [
      {
        group: "content.halo.run",
        version: "v1alpha1",
        kind: "Post",
        name: "post-1",
        displayLabel: "示例文章",
        permalink: "/archives/example",
        fields: [
          {
            path: "/spec/cover",
            attachmentNames: ["att-1"],
            estimatedReplacements: 1,
          },
        ],
      },
      {
        group: "",
        version: "v1alpha1",
        kind: "ConfigMap",
        name: "theme-config",
        fields: [
          {
            path: "/data/default",
            attachmentNames: ["att-1", "att-2"],
            estimatedReplacements: 2,
          },
        ],
      },
    ],
    attachments: [
      {
        attachmentName: "att-1",
        displayName: "att-1.png",
        referencedRecordCount: 2,
        byModel: [
          { group: "content.halo.run", version: "v1alpha1", kind: "Post", recordCount: 1 },
          { group: "", version: "v1alpha1", kind: "ConfigMap", recordCount: 1 },
        ],
        noReference: false,
      },
      {
        attachmentName: "att-2",
        displayName: "att-2.png",
        referencedRecordCount: 0,
        byModel: [],
        noReference: true,
      },
    ],
    sameLineageLiveAttachments: [],
    scanErrors: [],
    ...overrides,
  };
}

export function itemDetail(name: string, overrides: Partial<import("@/api/types").ItemDetail> = {}) {
  return {
    name,
    attachmentName: `att-${name}`,
    sourcePolicyName: "local-policy",
    targetPolicyName: "cdn-policy",
    uploadState: "TRANSFERRED" as const,
    bytesTransferred: 102400,
    totalBytes: 102400,
    newAttachmentName: `new-att-${name}`,
    newPermalink: `/upload/new-${name}.png`,
    newThumbnails: {},
    verifyStatus: "VERIFIED" as const,
    sourceSnapshot: {
      displayName: `${name}.png`,
      groupName: "default",
      ownerName: "admin",
      mediaType: "image/png",
      size: 102400,
      tags: ["blog"],
      permalink: `/upload/${name}.png`,
      thumbnails: {},
    },
    sourceCheck: {
      checkedAt: "2026-12-25T10:00:05Z",
      status: "OK" as const,
      changedFields: [],
    },
    targetCleanupState: "NONE" as const,
    oldAttachmentCleanupState: "KEPT" as const,
    ...overrides,
  };
}

export function rewriteItemDetail(
  name: string,
  overrides: Partial<import("@/api/types").RewriteItemDetail> = {}
) {
  return {
    name,
    record: {
      group: "content.halo.run",
      version: "v1alpha1",
      kind: "Post",
      name: "post-1",
    },
    displayLabel: "示例文章",
    permalink: "/archives/example",
    affectedAttachmentNames: ["att-1"],
    state: "REWRITTEN" as const,
    replacedCount: 2,
    fields: [
      {
        path: "/spec/cover",
        replacements: 1,
        attachmentNames: ["att-1"],
        beforeHash: "aaa",
        afterHash: "bbb",
      },
    ],
    ...overrides,
  };
}

export function healthCheckResult(
  overrides: Partial<import("@/api/types").HealthCheckResult> = {}
) {
  return {
    checkedAt: "2026-12-25T10:10:00Z",
    passed: true,
    failures: [],
    unverifiable: [],
    warnings: [],
    residualReferences: [],
    oldAttachmentChanges: [],
    cleanupPreview: {
      estimatedDelete: ["att-1"],
      estimatedRetainReferenced: [],
      estimatedRetainSharedObject: [],
      estimatedPolicyMissing: [],
      scanScopeNote: "扫描公开 API 可读的全部扩展记录。",
    },
    ...overrides,
  };
}

export function progressSnapshot(
  overrides: Partial<import("@/api/types").ProgressSnapshot> = {}
) {
  return {
    available: true,
    phase: "RUNNING" as const,
    paused: false,
    pauseRequested: false,
    computedAt: "2026-12-25T10:01:30Z",
    items: {
      total: 4,
      completed: 2,
      succeeded: 2,
      failed: 0,
      abandoned: 0,
      inProgress: 1,
    },
    bytes: {
      totalBytes: 409600,
      transferredBytes: 204800,
      percent: 50,
      percentBasis: "BYTES",
    },
    speedBytesPerSecond: 2097152,
    etaSeconds: 25,
    activeItems: [
      {
        itemName: "item-1",
        state: "UPLOADING" as const,
        bytesTransferred: 102400,
        totalBytes: 204800,
        speedBytesPerSecond: 1048576,
        percent: 50,
      },
    ],
    ...overrides,
  };
}

export function rollbackWarningsResult(
  overrides: Partial<import("@/api/types").RollbackWarningsResult> = {}
) {
  return {
    checkedAt: "2026-12-25T10:20:00Z",
    warnings: [
      {
        itemName: "item-1",
        attachmentName: "att-item-1",
        status: "MISSING" as const,
        changedFields: [],
      },
    ],
    sourceChecks: [],
    ...overrides,
  };
}
