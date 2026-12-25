import { describe, expect, it, vi, beforeEach } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
import ContentModerationView from "@/views/ContentModerationView.vue";
import { applyAuthSession, clearAuth } from "@/utils/auth";

const fetchMyReports = vi.fn();
const fetchPendingReports = vi.fn();
const resolveReport = vi.fn();

vi.mock("@/api/contentReport", () => ({
  fetchMyReports: () => fetchMyReports(),
  fetchPendingReports: () => fetchPendingReports(),
  resolveReport: (id: string, action: string) => resolveReport(id, action),
  REPORT_REASON_LABELS: { spam: "垃圾广告" },
  TARGET_TYPE_LABELS: { blog: "社区笔记", review: "服务评价" },
}));

const push = vi.fn();
vi.mock("vue-router", () => ({
  useRouter: () => ({ push, currentRoute: { value: { fullPath: "/content-moderation" } } }),
}));

function jwt(role: string): string {
  const body = btoa(JSON.stringify({ role })).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  return `eyJhbGciOiJIUzI1NiJ9.${body}.sig`;
}

describe("ContentModerationView", () => {
  beforeEach(() => {
    clearAuth();
    vi.clearAllMocks();
    fetchMyReports.mockResolvedValue([{ id: "1", targetType: "blog", targetId: "9", reason: "spam", status: "PENDING" }]);
    fetchPendingReports.mockResolvedValue([{ id: "2", targetType: "review", targetId: "8", reason: "spam" }]);
    resolveReport.mockResolvedValue(undefined);
  });

  it("未登录跳转登录页", async () => {
    mount(ContentModerationView);
    await flushPromises();
    expect(push).toHaveBeenCalledWith(
      expect.objectContaining({ name: "login" }),
    );
  });

  it("普通登录用户只看我的举报，不请求待处理工单", async () => {
    applyAuthSession(jwt("CONSUMER"));
    const wrapper = mount(ContentModerationView);
    await flushPromises();
    expect(fetchMyReports).toHaveBeenCalledTimes(1);
    expect(fetchPendingReports).not.toHaveBeenCalled();
    expect(wrapper.text()).toContain("社区笔记");
    expect(wrapper.text()).not.toContain("违规下架");
  });

  it("平台角色可查看并处置待处理工单", async () => {
    applyAuthSession(jwt("PLATFORM"));
    const wrapper = mount(ContentModerationView);
    await flushPromises();
    expect(fetchPendingReports).toHaveBeenCalledTimes(1);
    expect(wrapper.text()).toContain("服务评价");
    expect(wrapper.text()).toContain("违规下架");
    expect(wrapper.text()).toContain("驳回");
  });
});
