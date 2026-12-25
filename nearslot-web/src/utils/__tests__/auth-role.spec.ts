import { describe, expect, it, beforeEach } from "vitest";
import { getRole, isPlatform, applyAuthSession, clearAuth } from "@/utils/auth";

function jwt(payload: Record<string, unknown>): string {
  const body = btoa(JSON.stringify(payload)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  return `eyJhbGciOiJIUzI1NiJ9.${body}.sig`;
}

describe("auth role resolution", () => {
  beforeEach(() => {
    clearAuth();
  });

  it("从 JWT payload 解析 PLATFORM 角色并支持 isPlatform", () => {
    applyAuthSession(jwt({ role: "PLATFORM", uid: 1 }));
    expect(getRole()).toBe("PLATFORM");
    expect(isPlatform()).toBe(true);
  });

  it("CONSUMER 角色不作为平台管理员", () => {
    applyAuthSession(jwt({ role: "CONSUMER", uid: 2 }));
    expect(getRole()).toBe("CONSUMER");
    expect(isPlatform()).toBe(false);
  });

  it("非法令牌或缺失 role 不抛异常且返回空", () => {
    applyAuthSession("not-a-jwt");
    expect(getRole()).toBe("");
    expect(isPlatform()).toBe(false);
    applyAuthSession(jwt({ uid: 3 }));
    expect(getRole()).toBe("");
  });

  it("登出后角色清空", () => {
    applyAuthSession(jwt({ role: "PLATFORM" }));
    clearAuth();
    expect(getRole()).toBe("");
    expect(isPlatform()).toBe(false);
  });
});
