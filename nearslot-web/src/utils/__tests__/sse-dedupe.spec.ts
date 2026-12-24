/**
 * BL-FE-06：SSE 客户端事件去重与断线重放单测。
 * 覆盖：重连后服务端重放相同 seq 帧不重复回调；不同事件/不同 seq 正常分发；错误事件结束流。
 */
import { describe, expect, it, vi } from "vitest";
import { SseClient } from "@/utils/sse";

vi.mock("@/utils/auth", () => ({ buildAuthHeaders: () => ({ authorization: "Bearer test" }) }));
vi.mock("@/utils/request", () => ({ apiBaseUrl: "/api" }));

function sseResponse(chunks: string[], status = 200, drop = false): Response {
  const encoder = new TextEncoder();
  let i = 0;
  const body = new ReadableStream<Uint8Array>({
    pull(controller) {
      if (i >= chunks.length) {
        // drop=true 模拟流在传输途中断开（reader.read() 抛网络异常）而非正常 EOF
        if (drop) controller.error(new TypeError("network error"));
        else controller.close();
        return;
      }
      controller.enqueue(encoder.encode(chunks[i++]));
    },
  });
  return new Response(body, { status, headers: { "Content-Type": "text/event-stream" } });
}

function frame(type: string, seq: number, extra: Record<string, unknown> = {}): string {
  const data = JSON.stringify({ type, seq, ...extra });
  return `id: ${seq}\nevent: ${type}\ndata: ${data}\n\n`;
}

describe("SseClient 去重（BL-FE-06）", () => {
  it("断线重连后重放相同 seq/type 的帧只分发一次", async () => {
    const fetchMock = vi
      .fn()
      // 第一次：收到 meta(1) 与 plan(2) 后连接中断（流未正常结束）
      .mockResolvedValueOnce(sseResponse([frame("meta", 1, { conversationId: "c1" }), frame("plan", 2, { round: 1, tasks: [] })], 200, true))
      // 第二次：服务端重跑，seq 从 1 重新开始 → 与第一次完全重复；随后给出新进度
      .mockResolvedValueOnce(
        sseResponse([
          frame("meta", 1, { conversationId: "c1" }),
          frame("plan", 2, { round: 1, tasks: [] }),
          frame("progress", 3, { step: { taskId: "1", toolName: "querySlots", status: "COMPLETED" }, message: "ok" }),
        ]),
      );
    vi.stubGlobal("fetch", fetchMock);

    const onEvent = vi.fn();
    const client = new SseClient();
    await client.send({ url: "/agent/chat", body: { message: "hi" }, handlers: { onEvent } });

    // meta 只出现一次（第二次的 meta 被去重），plan 同理，progress 新事件正常到达
    expect(onEvent.mock.calls.map((c) => c[0].type)).toEqual(["meta", "plan", "progress"]);
    expect(fetchMock).toHaveBeenCalledTimes(2);
    vi.unstubAllGlobals();
  }, 15000);

  it("error 事件：回调一次后立即结束，不重连", async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(
        sseResponse([frame("meta", 1, { conversationId: "c2" }), frame("error", 2, { code: "50201", message: "blocked", retryable: false })]),
      );
    vi.stubGlobal("fetch", fetchMock);

    const onError = vi.fn();
    const client = new SseClient();
    await client.send({ url: "/agent/chat", body: { message: "删库" }, handlers: { onError } });

    expect(onError).toHaveBeenCalledTimes(1);
    expect(onError).toHaveBeenCalledWith({ code: "50201", message: "blocked", retryable: false });
    expect(fetchMock).toHaveBeenCalledTimes(1);
    vi.unstubAllGlobals();
  });

  it("4xx 认证失败不重连，回调 onError 且 retryable=false", async () => {
    const fetchMock = vi.fn().mockResolvedValueOnce(new Response("", { status: 401 }));
    vi.stubGlobal("fetch", fetchMock);

    const onError = vi.fn();
    const client = new SseClient();
    await client.send({ url: "/agent/chat", body: { message: "hi" }, handlers: { onError } });

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(onError).toHaveBeenCalledWith(expect.objectContaining({ code: 401, retryable: false }));
    vi.unstubAllGlobals();
  });

  it("confirm 事件：解析 confirmId/tool/reason 并透传 ttlSeconds（兼容旧 confirmToken/summary）", async () => {
    const fetchMock = vi.fn().mockResolvedValueOnce(
      sseResponse([
        frame("meta", 1, { conversationId: "c3" }),
        frame("confirm", 2, {
          confirmId: "tok-9",
          tool: "bookAppointment",
          reason: "该操作需二次确认",
          ttlSeconds: 300,
        }),
        frame("confirm", 3, { confirmToken: "legacy-1", summary: "旧字段摘要", ttlSeconds: 120 }),
      ]),
    );
    vi.stubGlobal("fetch", fetchMock);

    const events: unknown[] = [];
    const client = new SseClient();
    await client.send({
      url: "/agent/chat",
      body: { message: "帮我预约" },
      handlers: { onEvent: (e: unknown) => events.push(e) },
    });

    const confirms = (events as Array<Record<string, unknown>>).filter((e) => e.type === "confirm");
    expect(confirms).toHaveLength(2);
    expect(confirms[0]).toMatchObject({
      confirmId: "tok-9",
      tool: "bookAppointment",
      reason: "该操作需二次确认",
      ttlSeconds: 300,
    });
    expect(confirms[1]).toMatchObject({
      confirmId: "legacy-1",
      tool: "",
      reason: "旧字段摘要",
      ttlSeconds: 120,
    });
    vi.unstubAllGlobals();
  });
});
