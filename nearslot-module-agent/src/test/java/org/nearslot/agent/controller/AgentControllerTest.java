package org.nearslot.agent.controller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.agent.guard.CommandGuard;
import org.nearslot.agent.guard.ConfirmTokenService;
import org.nearslot.agent.plan.TwoPhasePlanner;
import org.nearslot.common.api.*;
import org.nearslot.common.context.UserHolder;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Agent 控制器单测（FR-5.1/5.2）。
 *
 * 直接调用方法而非 MockMvc：SSE 是异步流，用 SseEmitter 的 handler 捕获事件更直观。
 */
class AgentControllerTest {

    private CommandGuard guard;
    private ConfirmTokenService tokenService;
    private TwoPhasePlanner planner;
    private AgentController controller;

    @BeforeEach
    void setUp() {
        guard = mock(CommandGuard.class);
        tokenService = mock(ConfirmTokenService.class);
        planner = mock(TwoPhasePlanner.class);
        controller = new AgentController(guard, tokenService, planner, new org.nearslot.agent.config.AgentProperties());
        UserHolder.set(1001L);
    }

    @AfterEach
    void tearDown() { UserHolder.clear(); }

    /** BL-AI-02：对话在 sseExecutor 异步线程执行，测试需等待其落地（上限 2s）。 */
    private static void awaitAsync(Runnable assertion) {
        long deadline = System.currentTimeMillis() + 2000;
        AssertionError last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                assertion.run();
                return;
            } catch (AssertionError e) {
                last = e;
                try { Thread.sleep(50); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        }
        throw last != null ? last : new AssertionError("异步对话未在 2s 内完成");
    }

    /** 调用 StreamingResponseBody 并返回完整帧文本（BL-AI-02：写即到达，无需 await）。 */
    private String runChat(Map<String, String> body) throws Exception {
        var bodyWriter = controller.chat(body);
        assertNotNull(bodyWriter);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        bodyWriter.writeTo(out);
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("BLOCK 指令 -> 只发 meta + error，不调 planner")
    void blockDecision() throws Exception {
        when(guard.decide("删除所有")).thenReturn(CommandGuard.Decision.BLOCK);
        when(guard.blockReason()).thenReturn("不允许");

        String frames = runChat(Map.of("message", "删除所有"));
        assertTrue(frames.contains("event: meta"), "首事件必须是 meta");
        assertTrue(frames.contains("event: error"), "BLOCK 后必须有 error 事件");
        verify(planner, never()).plan(anyString());
        verifyNoInteractions(tokenService);
    }

    @Test
    @DisplayName("CONFIRM 指令 -> 签发令牌，不调 planner")
    void confirmDecision() throws Exception {
        when(guard.decide("取消预约")).thenReturn(CommandGuard.Decision.CONFIRM);
        when(tokenService.issue(eq(1001L), anyString())).thenReturn("tok");

        String frames = runChat(Map.of("message", "取消预约"));
        assertTrue(frames.contains("event: confirm"), "CONFIRM 后必须有 confirm 事件");
        assertTrue(frames.contains("confirmId"), "confirm 事件带 confirmId 字段");
        verify(planner, never()).plan(anyString());
    }

    @Test
    @DisplayName("ALLOW 指令 -> 生成计划并执行每一步")
    void allowDecisionExecutesPlan() throws Exception {
        when(guard.decide(anyString())).thenReturn(CommandGuard.Decision.ALLOW);
        var step = new TwoPhasePlanner.PlanStep(1, "queryMyAppointments", "查询");
        when(planner.plan(anyString())).thenReturn(new TwoPhasePlanner.Plan(List.of(step)));
        when(planner.execute(any(), eq(1001L), anyString())).thenReturn("您暂无预约");

        String frames = runChat(Map.of("message", "查订单"));
        verify(planner).execute(eq(step), eq(1001L), eq("查订单"));
        assertTrue(frames.contains("event: plan"));
        assertTrue(frames.contains("event: progress"));
    }

    @Test
    @DisplayName("空计划 -> 正常结束，不执行任何步")
    void emptyPlan() throws Exception {
        when(guard.decide(anyString())).thenReturn(CommandGuard.Decision.ALLOW);
        when(planner.plan(anyString())).thenReturn(new TwoPhasePlanner.Plan(List.of()));

        String frames = runChat(Map.of("message", "嗯"));
        verify(planner, never()).execute(any(), anyLong(), anyString());
        assertFalse(frames.contains("event: progress"));
    }

    /**
     * BL-AI-02 回归：SSE 帧必须含 event: / id: 行，data 顶层必须带 type 字段。
     * 此前 emitter.send(SseEvent) 把 record 序列化成裸 data JSON，前端按 SSE
     * 标准分发时全部丢弃（「前端收不到任何事件」）。这里用可捕获的 emitter
     * 断言三要素齐全，防契约回退。
     */
    /**
     * BL-AI-02 回归：SSE 帧必须含 id:/event:/data: 三行，data 顶层必须带 type。
     * 此前 emitter.send(SseEvent) 把 record 序列化成裸 data JSON，帧里没有
     * event:/id: 行，前端按 SSE 标准分发时全部丢弃（「前端收不到任何事件」）。
     * 现在直接捕获真实输出帧断言三要素，防契约回退。
     */
    @Test
    @DisplayName("BL-AI-02：真实帧含 id:/event:/data: 三行 + data 顶层 type")
    void framesCarryEventNameIdAndTopLevelType() throws Exception {
        when(guard.decide(anyString())).thenReturn(CommandGuard.Decision.ALLOW);
        var step = new TwoPhasePlanner.PlanStep(1, "queryMyAppointments", "查询");
        when(planner.plan(anyString())).thenReturn(new TwoPhasePlanner.Plan(List.of(step)));
        when(planner.execute(any(), eq(1001L), anyString())).thenReturn("您暂无预约");

        String frames = runChat(Map.of("message", "查订单"));
        // 每一帧都是 id:/event:/data: 三行结构
        assertTrue(frames.matches("(?s)(^|\\n)id: \\d+\\nevent: \\w+\\ndata: \\{.*\\}\\n\\n.*"),
            "帧结构必须是 id:/event:/data:\n\n，实际：" + frames);
        for (String frame : frames.split("\\n\\n")) {
            if (frame.isBlank()) continue;
            assertTrue(frame.startsWith("id: "), "帧必须以 id: 开头：" + frame);
            assertTrue(frame.contains("event: "), "帧必须含 event: 行：" + frame);
            String dataLine = java.util.Arrays.stream(frame.split("\\n"))
                .filter(l -> l.startsWith("data: ")).findFirst().orElse("");
            var payload = new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(dataLine.substring(6), java.util.Map.class);
            assertEquals(frame.split("\\n")[1].substring(7), payload.get("type"),
                "data.type 必须与 event 名一致");
        }
        assertTrue(frames.contains("\"conversationId\""), "meta.data 带 conversationId");
        assertTrue(frames.contains("\"round\":1"), "plan.data 带 round");
        assertTrue(frames.contains("\"step\""), "progress.data 带 step 对象");
    }

    @Test
    @DisplayName("评审 D-002：confirm 端点消费令牌并真正执行被挂起的操作")
    void confirmExecutesPendingOperation() {
        when(tokenService.consumeAndGet(1001L, "tok")).thenReturn("取消我的预约");
        when(planner.plan("取消我的预约")).thenReturn(new TwoPhasePlanner.Plan(List.of()));
        var res = controller.confirm(Map.of("confirmToken", "tok"));
        assertEquals(true, ((java.util.Map<?, ?>) res.getData()).get("executed"));
        verify(tokenService).consumeAndGet(1001L, "tok");
        verify(planner).plan("取消我的预约");
    }

    @Test
    @DisplayName("confirm 端点：无令牌 -> 401（不再返回 false 假成功）")
    void confirmWithoutToken() {
        when(tokenService.consumeAndGet(eq(1001L), isNull())).thenReturn(null);
        assertThrows(org.nearslot.common.exception.BaseException.class,
            () -> controller.confirm(Map.of()));
    }

    @Test
    @DisplayName("BL-AI-03：approved=false 拒绝 -> 令牌作废但不规划、不执行")
    void confirmRejectedDoesNotExecute() {
        when(tokenService.consumeAndGet(1001L, "tok")).thenReturn("取消我的预约");

        var res = controller.confirm(Map.of("confirmId", "tok", "approved", "false"));
        var data = (java.util.Map<?, ?>) res.getData();

        assertEquals(false, data.get("executed"), "拒绝时 executed 必须为 false");
        assertEquals(false, data.get("approved"));
        verify(tokenService).consumeAndGet(1001L, "tok");
        verify(planner, never()).plan(anyString());
        verify(planner, never()).execute(any(), anyLong(), anyString());
    }

    @Test
    @DisplayName("BL-AI-03：approved=true 批准 -> 规划并执行，返回 steps 与 executed=true")
    void confirmApprovedExecutes() {
        when(tokenService.consumeAndGet(1001L, "tok")).thenReturn("取消我的预约");
        var step = new TwoPhasePlanner.PlanStep(1, "queryMyAppointments", "查询");
        when(planner.plan("取消我的预约")).thenReturn(new TwoPhasePlanner.Plan(List.of(step)));
        when(planner.execute(eq(step), eq(1001L), eq("取消我的预约"))).thenReturn("您有 1 条预约");

        var res = controller.confirm(Map.of("confirmId", "tok", "approved", "true"));
        var data = (java.util.Map<?, ?>) res.getData();

        assertEquals(true, data.get("executed"));
        assertEquals(true, data.get("approved"));
        assertTrue(((java.util.List<?>) data.get("steps")).size() == 1);
        verify(planner).execute(step, 1001L, "取消我的预约");
    }

    @Test
    @DisplayName("BL-AI-03：缺省 approved（旧调用方只带 confirmToken）按批准处理，保持向后兼容")
    void confirmLegacyPayloadDefaultsToApproved() {
        when(tokenService.consumeAndGet(1001L, "tok")).thenReturn("查看我的预约");
        when(planner.plan("查看我的预约")).thenReturn(new TwoPhasePlanner.Plan(List.of()));

        var res = controller.confirm(Map.of("confirmToken", "tok"));
        var data = (java.util.Map<?, ?>) res.getData();

        assertEquals(true, data.get("executed"));
        verify(planner).plan("查看我的预约");
    }

    @Test
    @DisplayName("BL-AI-03：已消费/过期的令牌 -> 401，不执行")
    void confirmExpiredTokenRejected() {
        when(tokenService.consumeAndGet(1001L, "stale")).thenReturn(null);

        assertThrows(org.nearslot.common.exception.BaseException.class,
            () -> controller.confirm(Map.of("confirmId", "stale", "approved", "true")));
        verify(planner, never()).plan(anyString());
    }
}
