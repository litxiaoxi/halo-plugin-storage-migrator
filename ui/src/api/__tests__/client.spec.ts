import { AxiosError, type AxiosInstance, type AxiosResponse } from "axios";
import { describe, expect, it, vi } from "vitest";
import { generateApiClient, STORAGE_MIGRATOR_API_PREFIX } from "../client";
import {
  ERROR_CODES,
  MigrationApiError,
  normalizeApiError,
  detailStringList,
} from "../errors";

function fakeAxios(response: unknown = {}) {
  const request = vi.fn().mockResolvedValue({ data: response });
  const instance = { request, defaults: {} } as unknown as AxiosInstance;
  return { instance, request };
}

function expectLastRequest(
  request: ReturnType<typeof vi.fn>,
  expected: Record<string, unknown>
) {
  const call = request.mock.calls[request.mock.calls.length - 1]?.[0] as Record<string, unknown>;
  const normalized = { ...call };
  if (typeof normalized.data === "string") {
    try {
      normalized.data = JSON.parse(normalized.data);
    } catch {
      // Keep non-JSON payloads as-is.
    }
  }
  expect(normalized).toMatchObject(expected);
}

function axiosErrorWith(status: number, data: unknown, message = "Request failed") {
  const response = {
    status,
    statusText: "",
    headers: {},
    config: {},
    data,
  } as AxiosResponse;
  return new AxiosError(message, "ERR_BAD_REQUEST", undefined, undefined, response);
}

describe("generateApiClient", () => {
  it("uses the console API prefix and HTTP verbs", async () => {
    const { instance, request } = fakeAxios({ items: [] });
    const client = generateApiClient(instance);

    await client.listPolicies();
    expectLastRequest(request, {
      method: "GET",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/policies`,
    });

    await client.precheck({
      sourcePolicyName: "a",
      targetPolicyName: "b",
      attachmentNames: ["att-1"],
    });
    expectLastRequest(request, {
      method: "POST",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/precheck`,
      data: {
        sourcePolicyName: "a",
        targetPolicyName: "b",
        attachmentNames: ["att-1"],
      },
    });

    await client.preview({
      sourcePolicyName: "a",
      targetPolicyName: "b",
      attachmentNames: ["att-1"],
      options: { rewriteReferences: false },
    });
    expectLastRequest(request, {
      method: "POST",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/preview`,
      data: {
        sourcePolicyName: "a",
        targetPolicyName: "b",
        attachmentNames: ["att-1"],
        options: { rewriteReferences: false },
      },
    });

    await client.activeJob();
    expectLastRequest(request, {
      method: "GET",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/active-job`,
    });

    await client.createJob({
      sourcePolicyName: "a",
      targetPolicyName: "b",
      attachmentNames: ["att-1"],
      options: { rewriteReferences: true },
    });
    expectLastRequest(request, {
      method: "POST",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/jobs`,
      data: {
        sourcePolicyName: "a",
        targetPolicyName: "b",
        attachmentNames: ["att-1"],
        options: { rewriteReferences: true },
      },
    });
  });

  it("builds query params and encodes path segments", async () => {
    const { instance, request } = fakeAxios({ items: [], total: 0 });
    const client = generateApiClient(instance);

    await client.listAttachments({ policy: "local-policy" });
    expectLastRequest(request, {
      method: "GET",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/attachments?policy=local-policy`,
    });

    await client.listAttachments({
      policy: "local-policy",
      keyword: "cover",
      mediaType: "image",
      groupName: "group-a",
      status: "unfinished",
      page: 2,
      size: 200,
    });
    expectLastRequest(request, {
      method: "GET",
      url:
        `${STORAGE_MIGRATOR_API_PREFIX}/attachments?policy=local-policy` +
        "&keyword=cover&mediaType=image&groupName=group-a" +
        "&status=unfinished&page=2&size=200",
    });

    await client.listAttachmentGroups();
    expectLastRequest(request, {
      method: "GET",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/attachment-groups`,
    });

    await client.getNetworkSpeed();
    expectLastRequest(request, {
      method: "GET",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/network-speed`,
    });

    await client.listJobs({ page: 1, size: 20 });
    expectLastRequest(request, {
      method: "GET",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/jobs?page=1&size=20`,
    });

    await client.getJob("job/with space");
    expectLastRequest(request, {
      method: "GET",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/jobs/job%2Fwith%20space`,
    });

    await client.getJob("job-1", { includeLists: false });
    expectLastRequest(request, {
      method: "GET",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/jobs/job-1?includeLists=false`,
    });

    await client.listJobItems("job-1", { page: 2, size: 50, state: "FAILED" });
    expectLastRequest(request, {
      method: "GET",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/jobs/job-1/items?state=FAILED&page=2&size=50`,
    });

    await client.listJobRewriteItems("job-1", {
      page: 1,
      size: 20,
      state: "ROLLBACK_CONFLICT",
    });
    expectLastRequest(request, {
      method: "GET",
      url:
        `${STORAGE_MIGRATOR_API_PREFIX}/jobs/job-1/rewrite-items` +
        "?state=ROLLBACK_CONFLICT&page=1&size=20",
    });

    await client.rewriteDecision("job-1", { rewriteReferences: false });
    expectLastRequest(request, {
      method: "POST",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/jobs/job-1/rewrite-decision`,
      data: { rewriteReferences: false },
    });

    await client.forceAbortJob("job-1", { confirm: true, reason: "stuck" });
    expectLastRequest(request, {
      method: "POST",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/jobs/job-1/force-abort`,
      data: { confirm: true, reason: "stuck" },
    });

    await client.cleanupRetry("job-1", {});
    expectLastRequest(request, {
      method: "POST",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/jobs/job-1/cleanup-retry`,
      data: {},
    });

    await client.forceFinalizeCleanupItem("job-1", "item/1", {
      confirm: true,
      reason: "stuck finalizer",
      target: "OLD_ATTACHMENT",
    });
    expectLastRequest(request, {
      method: "POST",
      url: `${STORAGE_MIGRATOR_API_PREFIX}/jobs/job-1/cleanup-items/item%2F1/force-finalize`,
      data: { confirm: true, reason: "stuck finalizer", target: "OLD_ATTACHMENT" },
    });
  });

  it("normalizes backend errors to MigrationApiError", async () => {
    const request = vi
      .fn()
      .mockRejectedValue(
        axiosErrorWith(409, {
          code: ERROR_CODES.TASK_ALREADY_ACTIVE,
          message: "已有未收尾的迁移任务",
          details: { activeJobName: "job-1", phase: "RUNNING", purpose: "MIGRATION" },
        })
      );
    const client = generateApiClient({ request, defaults: {} } as unknown as AxiosInstance);

    await expect(
      client.createJob({
        sourcePolicyName: "a",
        targetPolicyName: "b",
        attachmentNames: ["att-1"],
      })
    ).rejects.toMatchObject({
      name: "MigrationApiError",
      code: ERROR_CODES.TASK_ALREADY_ACTIVE,
      status: 409,
      message: "已有未收尾的迁移任务",
      details: { activeJobName: "job-1" },
    });
  });
});

describe("normalizeApiError", () => {
  it("maps backend codes to Chinese fallbacks when message is empty", () => {
    const error = normalizeApiError(
      axiosErrorWith(422, { code: ERROR_CODES.PRECHECK_INCOMPATIBLE, message: "" })
    );
    expect(error.code).toBe(ERROR_CODES.PRECHECK_INCOMPATIBLE);
    expect(error.status).toBe(422);
    expect(error.message).toContain("不兼容");
  });

  it("maps standard Halo HTTP statuses and network failures", () => {
    expect(normalizeApiError(axiosErrorWith(401, { detail: "Unauthorized" })).message).toBe(
      "未登录或登录已过期，请重新登录"
    );
    expect(normalizeApiError(axiosErrorWith(403, {})).message).toContain("无权限");
    expect(normalizeApiError(axiosErrorWith(500, {})).message).toContain("服务端内部错误");

    const networkError = new AxiosError("Network Error", "ERR_NETWORK");
    expect(normalizeApiError(networkError).code).toBe("network.error");
    expect(normalizeApiError(networkError).message).toContain("网络连接失败");
  });

  it("keeps already normalized errors and wraps unknown errors", () => {
    const original = new MigrationApiError("自定义错误", { code: "custom", status: 400 });
    expect(normalizeApiError(original)).toBe(original);
    expect(normalizeApiError(new Error("boom"), "兜底")).toMatchObject({
      code: "unknown",
      message: "boom",
    });
    expect(normalizeApiError("oops", "兜底")).toMatchObject({
      code: "unknown",
      message: "兜底",
    });
  });

  it("exposes detail helpers", () => {
    expect(detailStringList({ attachmentNames: ["a", 1, "b"] }, "attachmentNames")).toEqual([
      "a",
      "b",
    ]);
    expect(detailStringList({}, "missing")).toEqual([]);
  });
});
