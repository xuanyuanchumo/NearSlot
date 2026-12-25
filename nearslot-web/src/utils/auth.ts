/**
 * 鉴权上下文工具
 *
 * 约束（docs/standards/frontend.md §2、docs/api/design.md §4）：
 * - AT 存 Pinia（persistedstate 持久化），请求头名小写 authorization: Bearer <AT>；
 * - AT 为空时绝不写 authorization 头，杜绝 "Bearer null"；
 * - RT 只能通过 请求头 Refresh-Token（内存态）或 HttpOnly Cookie 传递，前端永不落地 localStorage；
 * - 本文件的 memoryRefreshToken 只活在内存，刷新页面即失效，属于双通道中的"请求头优先"那一半。
 */
import { pinia } from "@/stores";
import { useUserStore } from "@/stores/user";
import type { UserLevel } from "@/types/api";

/** 内存态 RT（可空）：仅当后端以响应体返回 RT 时才使用，默认走 HttpOnly Cookie */
let memoryRefreshToken = "";

export function getAccessToken(): string {
  return useUserStore(pinia).accessToken;
}

export function getUserId(): string {
  return useUserStore(pinia).userId;
}

export function getLevel(): UserLevel {
  return useUserStore(pinia).level;
}

/** 仅解析 JWT payload 的 role，不做签名校验（签名由服务端强校验，前端仅用于菜单显隐） */
function getRoleFromJwt(token: string): string {
  const parts = token.split(".");
  if (parts.length < 2) return "";
  try {
    const base64 = parts[1].replace(/-/g, "+").replace(/_/g, "/");
    const pad = base64.length % 4 === 0 ? "" : "=".repeat(4 - (base64.length % 4));
    const payload = JSON.parse(atob(base64 + pad)) as { role?: unknown };
    return typeof payload.role === "string" ? payload.role : "";
  } catch {
    return "";
  }
}

export function getRole(): string {
  const store = useUserStore(pinia);
  if (store.role) return store.role;
  return getRoleFromJwt(store.accessToken);
}

export function isPlatform(): boolean {
  return getRole() === "PLATFORM";
}

/** 是否已登录（AT 非空即视为已登录，服务端仍会二次校验） */
export function isLoggedIn(): boolean {
  return getAccessToken().trim().length > 0;
}

/** 写入会话（刷新成功后同步 userId / level） */
export function applyAuthSession(
  accessToken: string,
  profile?: { userId?: string; level?: UserLevel; role?: string },
): void {
  useUserStore(pinia).setToken(accessToken, {
    ...profile,
    role: profile?.role ?? getRoleFromJwt(accessToken),
  });
}

/** 清空会话（AT / userId / level 全清；RT 由后端 Cookie 失效控制） */
export function clearAuth(): void {
  setMemoryRefreshToken(null);
  useUserStore(pinia).logout();
}

export function getMemoryRefreshToken(): string {
  return memoryRefreshToken;
}

export function setMemoryRefreshToken(token: string | null): void {
  memoryRefreshToken = token ?? "";
}

/**
 * 构造鉴权请求头。
 * authorization 头名小写；值为空时整条头不出现（禁止 Bearer null / Bearer undefined）。
 */
export function buildAuthHeaders(): Record<string, string> {
  const headers: Record<string, string> = {};
  const token = getAccessToken();
  if (token && token.trim().length > 0) {
    headers.authorization = `Bearer ${token.trim()}`;
  }
  if (memoryRefreshToken) {
    headers["Refresh-Token"] = memoryRefreshToken;
  }
  return headers;
}
