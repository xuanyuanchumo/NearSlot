/**
 * BL-FE-05：token 过期静默刷新单测（纯单元，无真实网络/浏览器路由）。
 *
 * 验证：
 * - 401 + X-Auth-Reason: token-expired → 调用一次 /auth/refresh，成功后重放原请求并返回业务 data；
 * - 并发两个过期请求 → 单飞只刷新一次；
 * - 刷新失败（X-Token-Refresh: failed）→ 清会话并只提示一次，不重放；
 * - 刷新成功但重放仍 401（带 token-expired）→ 不再二次刷新（防死循环）；
 * - no-session / superseded → 直接登出不刷新。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { AxiosAdapter, InternalAxiosRequestConfig } from "axios";

const mocks = vi.hoisted(() => ({
  gotoLogin: vi.fn(async () => undefined),
  error: vi.fn(),
  warning: vi.fn(),
  success: vi.fn(),
  info: vi.fn(),
}));
vi.mock("@/utils/navigation", () => ({ gotoLogin: mocks.gotoLogin }));
vi.mock("element-plus", () => ({
  ElMessage: { error: mocks.error, warning: mocks.warning, success: mocks.success, info: mocks.info },
}));

import axios, { AxiosError, AxiosHeaders, type AxiosResponse } from "axios";
import { service, BizCode } from "@/utils/request";
import { pinia } from "@/stores";
import { useUserStore } from "@/stores/user";

function raw(config: InternalAxiosRequestConfig, status: number, data: unknown, headers: Record<string, string> = {}): AxiosResponse {
  return {
    data,
    status,
    statusText: String(status),
    headers: AxiosHeaders.from(headers),
    config,
    request: {},
  };
}

/** 自定义 adapter 需自行按 HTTP 状态 reject（等价于 axios 默认 settle 语义）。 */
function reply(config: InternalAxiosRequestConfig, status: number, data: unknown, headers: Record<string, string> = {}): AxiosResponse {
  const response = raw(config, status, data, headers);
  if (status >= 400) {
    throw new AxiosError("Request failed with status code " + status, AxiosError.ERR_BAD_REQUEST, config, {}, response);
  }
  return response;
}

describe("request.ts token 静默刷新（BL-FE-05）", () => {
  const originalAdapter = service.defaults.adapter;
  const originalPost = axios.post;
  const userStore = useUserStore(pinia);

  beforeEach(() => {
    vi.clearAllMocks();
    userStore.login({ accessToken: "old-at", userId: "1001", level: 0 });
    window.history.replaceState({}, "", "/appointments");
  });

  afterEach(() => {
    service.defaults.adapter = originalAdapter;
    axios.post = originalPost;
  });

  it("token-expired → 刷新一次并重放原请求，返回业务 data", async () => {
    let calls = 0;
    const adapter: AxiosAdapter = async (config) => {
      calls += 1;
      if (calls === 1) {
        return reply(config, 401, { code: BizCode.TOKEN_EXPIRED, message: "expired" }, { "X-Auth-Reason": "token-expired" });
      }
      // 重放请求必须带新 AT
      expect(String(config.headers.get("authorization"))).toBe("Bearer new-at");
      return reply(config, 200, { code: 200, message: "ok", data: { hello: "world" } });
    };
    service.defaults.adapter = adapter;
    axios.post = vi.fn(async () => ({
      data: { code: 200, data: { accessToken: "new-at" } },
      status: 200,
      statusText: "OK",
      headers: { "x-token-refresh": "ok" },
      config: {},
    })) as unknown as typeof axios.post;

    const result = await service.get("/orders/mine");

    expect((result as unknown as { hello: string }).hello).toBe("world");
    expect(calls).toBe(2);
    expect(axios.post).toHaveBeenCalledTimes(1);
    expect(userStore.accessToken).toBe("new-at");
    expect(mocks.gotoLogin).not.toHaveBeenCalled();
  });

  it("并发两个过期请求只刷新一次（单飞）", async () => {
    let refreshCalls = 0;
    const adapter: AxiosAdapter = async (config) => {
      if (String(config.headers.get("authorization")) === "Bearer old-at") {
        return reply(config, 401, { code: BizCode.TOKEN_EXPIRED, message: "expired" }, { "X-Auth-Reason": "token-expired" });
      }
      return reply(config, 200, { code: 200, message: "ok", data: { url: config.url } });
    };
    service.defaults.adapter = adapter;
    axios.post = vi.fn(async () => {
      refreshCalls += 1;
      await new Promise((r) => setTimeout(r, 10));
      return {
        data: { code: 200, data: { accessToken: "new-at-2" } },
        status: 200,
        statusText: "OK",
        headers: { "x-token-refresh": "ok" },
        config: {},
      };
    }) as unknown as typeof axios.post;

    const [a, b] = await Promise.all([service.get("/orders/a"), service.get("/orders/b")]);

    expect((a as unknown as { url: string }).url).toBe("/orders/a");
    expect((b as unknown as { url: string }).url).toBe("/orders/b");
    expect(refreshCalls).toBe(1);
    expect(axios.post).toHaveBeenCalledTimes(1);
  });

  it("刷新失败（X-Token-Refresh: failed）→ 清会话、提示一次、不重放", async () => {
    let replayCalls = 0;
    const adapter: AxiosAdapter = async (config) => {
      if (String(config.headers.get("authorization")) === "Bearer old-at") {
        return reply(config, 401, { code: BizCode.TOKEN_EXPIRED, message: "expired" }, { "X-Auth-Reason": "token-expired" });
      }
      replayCalls += 1;
      return reply(config, 200, { code: 200, data: {} });
    };
    service.defaults.adapter = adapter;
    axios.post = vi.fn(async () => ({
      data: { code: 40101, message: "会话已失效" },
      status: 401,
      statusText: "Unauthorized",
      headers: { "x-token-refresh": "failed" },
      config: {},
    })) as unknown as typeof axios.post;

    await expect(service.get("/orders/mine")).rejects.toMatchObject({ code: BizCode.UNAUTHORIZED });
    expect(replayCalls).toBe(0);
    expect(userStore.accessToken).toBe("");
    expect(mocks.gotoLogin).toHaveBeenCalledTimes(1);
    expect(mocks.error).toHaveBeenCalledTimes(1);
  });

  it("重放后仍 token-expired → 不再二次刷新（每请求最多重放一次）", async () => {
    const adapter: AxiosAdapter = async (config) =>
      reply(config, 401, { code: BizCode.TOKEN_EXPIRED, message: "expired" }, { "X-Auth-Reason": "token-expired" });
    service.defaults.adapter = adapter;
    const postSpy = vi.fn(async () => ({
      data: { code: 200, data: { accessToken: "still-bad-at" } },
      status: 200,
      statusText: "OK",
      headers: { "x-token-refresh": "ok" },
      config: {},
    }));
    axios.post = postSpy as unknown as typeof axios.post;

    await expect(service.get("/orders/mine")).rejects.toMatchObject({ code: BizCode.UNAUTHORIZED });
    expect(postSpy).toHaveBeenCalledTimes(1);
    // 重放仍失败：清理会话并回登录页，而不是继续重试
    expect(userStore.accessToken).toBe("");
    expect(mocks.gotoLogin).toHaveBeenCalled();
  });

  it("no-session → 直接登出不刷新", async () => {
    service.defaults.adapter = async (config) =>
      reply(config, 401, { code: BizCode.UNAUTHORIZED, message: "no" }, { "X-Auth-Reason": "no-session" });
    axios.post = vi.fn() as unknown as typeof axios.post;

    await expect(service.get("/orders/mine")).rejects.toMatchObject({ code: BizCode.UNAUTHORIZED });
    expect(axios.post).not.toHaveBeenCalled();
    expect(userStore.accessToken).toBe("");
    expect(mocks.gotoLogin).toHaveBeenCalled();
  });
});



