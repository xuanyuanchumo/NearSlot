import { describe, expect, it, vi, beforeEach } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
import ElementPlus from "element-plus";
import NotificationListView from "../NotificationListView.vue";
import * as api from "@/api/notification";

// mock api 模块（BL-FE-04 组件测试：mock 边界为 api 层）
vi.mock("@/api/notification", () => ({
  fetchNotifications: vi.fn(),
  fetchUnreadCount: vi.fn(),
  markRead: vi.fn(),
  markAllRead: vi.fn(),
}));

const mockedApi = vi.mocked(api);

const sample: api.NotificationItem[] = [
  { id: "1", type: "reply", title: "商家回复了你的评价", content: "感谢反馈", refId: "9001", isRead: false },
  { id: "2", type: "like", title: "收到新的点赞", content: "你的笔记收到点赞", refId: "5001", isRead: true },
];

describe("NotificationListView", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mockedApi.fetchNotifications.mockResolvedValue(sample);
  });

  it("渲染通知列表与类型徽标", async () => {
    const wrapper = mount(NotificationListView, { global: { plugins: [ElementPlus] } });
    await flushPromises();
    const text = wrapper.text();
    expect(text).toContain("商家回复了你的评价");
    expect(text).toContain("收到新的点赞");
    expect(wrapper.findAll("li").length).toBe(2);
  });

  it("未读条目显示未读标识，点击调用 markRead 后局部更新为已读", async () => {
    const wrapper = mount(NotificationListView, { global: { plugins: [ElementPlus] } });
    await flushPromises();
    const unreadItem = wrapper.findAll("li")[0];
    expect(unreadItem.classes()).toContain("ns-item-unread");
    await unreadItem.trigger("click");
    await flushPromises();
    expect(mockedApi.markRead).toHaveBeenCalledWith("1");
    // 组件语义：handleRead 成功后局部 item.isRead = true（不重拉列表）
    expect(wrapper.findAll("li")[0].classes()).not.toContain("ns-item-unread");
  });

  it("全部已读按钮：unread=0 时禁用", async () => {
    mockedApi.fetchNotifications.mockResolvedValue(
      sample.map((x) => ({ ...x, isRead: true })),
    );
    const wrapper = mount(NotificationListView, { global: { plugins: [ElementPlus] } });
    await flushPromises();
    const btn = wrapper
      .findAll("button")
      .find((b) => b.text().replace(/\s+/g, "").includes("全部已读"));
    expect(btn, "html=" + wrapper.html().slice(0, 600)).toBeTruthy();
    // element-plus el-button disabled 渲染为原生 disabled attr + is-disabled class
    expect(btn!.attributes("disabled")).toBeDefined();
  });
});
