import { describe, expect, it, vi, beforeEach } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
import ElementPlus from "element-plus";
import AgentChatView from "../AgentChatView.vue";
import * as api from "@/api/agent";

// mock 边界：api 层（SSE 流由 utils/sse.ts 处理，本测试聚焦「确认/拒绝」交互闭环）
vi.mock("@/api/agent", () => ({
  submitConfirmDecision: vi.fn(),
}));

const mockedApi = vi.mocked(api);

/** 直接注入一个待确认的 confirm 事件（绕开真实 SSE 流） */
async function mountWithConfirm() {
  const wrapper = mount(AgentChatView, {
    global: {
      plugins: [ElementPlus],
      stubs: {
        RouterLink: true,
        Loading: true,
        WarningFilled: true,
        CircleCheck: true,
        CircleClose: true,
      },
      mocks: { $router: { push: vi.fn() } },
    },
  });
  await flushPromises();
  // 组件内部 handleEvent 不可直接访问：通过组件实例的 expose 或直接设置响应式状态
  const vm = wrapper.vm as unknown as {
    confirmEvent: { type: string; confirmId: string; tool: string; reason?: string } | null;
    messages: { content: string }[];
    stageText: string;
  };
  vm.confirmEvent = {
    type: "confirm",
    confirmId: "tok-1",
    tool: "bookAppointment",
    reason: "该操作需二次确认：我要取消预约",
  };
  await flushPromises();
  return { wrapper, vm };
}

describe("AgentChatView 确认/拒绝闭环（BL-AI-03）", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("拒绝：调用 confirm 带 approved=false，且不续流、不执行，给出未执行回执", async () => {
    mockedApi.submitConfirmDecision.mockResolvedValue({
      executed: false,
      approved: false,
      instruction: "我要取消预约",
      steps: [],
    });
    const { wrapper, vm } = await mountWithConfirm();
    const text = wrapper.text();
    expect(text).toContain("需要您确认的操作");

    // 点击「拒绝」按钮（第二个按钮）
    const buttons = wrapper.findAll("button");
    const rejectBtn = buttons.find((b) => b.text().includes("拒绝"));
    expect(rejectBtn, "必须存在拒绝按钮").toBeTruthy();
    await rejectBtn!.trigger("click");
    await flushPromises();

    expect(mockedApi.submitConfirmDecision).toHaveBeenCalledWith(
      expect.objectContaining({ confirmId: "tok-1", approved: false }),
    );
    // 关键回归：拒绝后 confirmEvent 清空，且不再创建新的「继续」流/消息
    expect(vm.confirmEvent).toBeNull();
    const assistantTexts = vm.messages.filter((m) => m.content).map((m) => m.content);
    expect(assistantTexts.join("\n")).toContain("已拒绝该操作");
    expect(assistantTexts.join("\n")).not.toContain("继续");
    expect(wrapper.text()).toContain("已拒绝");
  });

  it("批准：调用 confirm 带 approved=true，并展示后端返回的执行结果", async () => {
    mockedApi.submitConfirmDecision.mockResolvedValue({
      executed: true,
      approved: true,
      instruction: "我要取消预约",
      steps: ["queryMyAppointments: 您有 1 条预约"],
    });
    const { wrapper, vm } = await mountWithConfirm();

    const approveBtn = wrapper.findAll("button").find((b) => b.text().includes("确认执行"));
    expect(approveBtn).toBeTruthy();
    await approveBtn!.trigger("click");
    await flushPromises();

    expect(mockedApi.submitConfirmDecision).toHaveBeenCalledWith(
      expect.objectContaining({ confirmId: "tok-1", approved: true }),
    );
    expect(vm.confirmEvent).toBeNull();
    expect(vm.messages.map((m) => m.content).join("\n")).toContain("您有 1 条预约");
    expect(vm.stageText).toContain("已确认");
  });

  it("后端返回 executed=false（即使 approved=true 的异常兜底）也按未执行处理，不续流", async () => {
    mockedApi.submitConfirmDecision.mockResolvedValue({
      executed: false,
      approved: true,
      steps: [],
    });
    const { wrapper, vm } = await mountWithConfirm();
    const approveBtn = wrapper.findAll("button").find((b) => b.text().includes("确认执行"));
    await approveBtn!.trigger("click");
    await flushPromises();

    expect(vm.messages.map((m) => m.content).join("\n")).toContain("已拒绝该操作");
    expect(vm.stageText).toContain("已拒绝");
  });
});
