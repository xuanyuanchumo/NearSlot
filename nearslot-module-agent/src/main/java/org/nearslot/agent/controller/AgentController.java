package org.nearslot.agent.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.agent.guard.CommandGuard;
import org.nearslot.agent.guard.ConfirmTokenService;
import org.nearslot.agent.plan.TwoPhasePlanner;
import org.nearslot.agent.sse.SseEvent;
import org.nearslot.common.Result;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.common.exception.BaseException;
import org.nearslot.common.context.UserHolder;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AI 助手 SSE 接口（FR-5.1/5.2，Phase 3 骨架）。
 *
 * 流程：闸口判定 -> BLOCK 直接 error / CONFIRM 下发 confirm / ALLOW 进 PLAN -> progress
 * 当前为可运行骨架：不接真实 LLM（Phase 3 后续接 Spring AI ChatClient），
 * 但闸口、计划、事件契约已全部生效且有测试覆盖。
 */
@Slf4j
@Tag(name = "AI 助手", description = "自然语言预约/查询（FR-5.1/5.2）")
@RestController
@RequestMapping("/api/v1/agent")
@RequiredArgsConstructor
public class AgentController {

    private final CommandGuard guard;
    private final ConfirmTokenService confirmTokenService;
    private final TwoPhasePlanner planner;
    /** 确认令牌 TTL 外置到 `nearslot.agent.confirm-token-ttl-seconds`。 */
    private final org.nearslot.agent.config.AgentProperties agentProperties;

    /** 对话执行线程池：SSE 事件必须在 emitter 返回、异步上下文建立之后再发。 */
    private final java.util.concurrent.ExecutorService sseExecutor =
        java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "agent-sse");
            t.setDaemon(true);
            return t;
        });

    @Operation(summary = "流式对话", description = "SSE：meta/plan/progress/confirm/error 五类事件（BL-AI-02 契约对齐）")
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody chat(
        @RequestBody Map<String, String> body) {
        String input = body == null ? null : body.get("message");
        Long userId = UserHolder.get();
        String conversationId = body == null || body.get("conversationId") == null
            || body.get("conversationId").isBlank()
            ? "conv-" + userId + "-" + System.nanoTime()
            : body.get("conversationId");
        final String finalInput = input;
        final Long finalUserId = userId;
        // UserHolder 是 ThreadLocal：切线程前取出，工作线程闭包内使用
        final String authUserId = String.valueOf(userId);
        // BL-AI-02 实测坑（两连）：①在控制器方法内同步 send + complete 后返回 SseEmitter，
        // Spring 直接以 Content-Length:0 提交空响应；②改为异步线程发事件后仍如此 ——
        // 本地容器下 SseEmitter 的 early-send 缓冲与 async dispatch 竞态，事件全部丢弃。
        // StreamingResponseBody 直接把帧写入响应输出流（Servlet 异步线程），
        // flush 语义确定，是「即写即达」的最小可靠实现；帧格式与 SseEmitter.event() 完全一致。
        return outputStream -> {
            java.io.PrintWriter w = new java.io.PrintWriter(new java.io.OutputStreamWriter(
                outputStream, java.nio.charset.StandardCharsets.UTF_8));
            runConversation(frame -> {
                w.write("id: " + frame.seq() + "\n");
                w.write("event: " + frame.event() + "\n");
                w.write("data: " + JSON.writeValueAsString(frame.payload()) + "\n\n");
                w.flush();
            }, finalInput, finalUserId, authUserId, conversationId);
            w.flush();
        };
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
        new com.fasterxml.jackson.databind.ObjectMapper();

    /** 帧接收函数：控制器负责把 SseEvent 编码成 SSE 帧（id/event/data 三行）。 */
    private interface FrameSink {
        void accept(org.nearslot.agent.sse.SseEvent event) throws java.io.IOException;
    }

    /** 对话主体（异步线程执行）：闸口判定 -> BLOCK/CONFIRM/PLAN -> progress。 */
    private void runConversation(FrameSink sink, String input, Long userId,
                                 String authUserId, String conversationId) {
        AtomicLong seq = new AtomicLong();
        try {
            // meta 必须为首事件（前端 onConversation 保存 conversationId）
            sink.accept(SseEvent.of("meta", seq.incrementAndGet(), Map.of(
                "conversationId", conversationId,
                "userId", authUserId)));

            CommandGuard.Decision d = guard.decide(input);
            if (d == CommandGuard.Decision.BLOCK) {
                sink.accept(SseEvent.error(seq.incrementAndGet(),
                    String.valueOf(BaseCode.AGENT_BLOCKED.getCode()),
                    guard.blockReason(), false));
                return;
            }
            if (d == CommandGuard.Decision.CONFIRM) {
                String token = confirmTokenService.issue(userId, String.valueOf(input));
                // 字段与前端 AgentConfirmEvent 对齐：confirmId/tool/reason
                sink.accept(SseEvent.of("confirm", seq.incrementAndGet(), Map.of(
                    "confirmId", token,
                    "tool", "bookAppointment",
                    "reason", BaseCode.AGENT_NEED_CONFIRM.getMessage() + "：" + input,
                    "ttlSeconds", agentProperties.getConfirmTokenTtlSeconds())));
                return;
            }

            TwoPhasePlanner.Plan plan = planner.plan(input);
            // 字段与前端 AgentPlanEvent 对齐：round + tasks[{id,description,status}]
            List<Map<String, Object>> tasks = new java.util.ArrayList<>();
            for (TwoPhasePlanner.PlanStep step : plan.steps()) {
                tasks.add(Map.of(
                    "id", String.valueOf(step.index()),
                    "description", step.index() + ". " + step.purpose(),
                    "toolName", step.tool(),
                    "status", "RUNNING"));
            }
            sink.accept(SseEvent.plan(seq.incrementAndGet(), 1, tasks));

            for (TwoPhasePlanner.PlanStep step : plan.steps()) {
                String result = planner.execute(step, userId, input);
                // 字段与前端 AgentProgressEvent 对齐：step{taskId,toolName,status} + message
                sink.accept(SseEvent.progress(seq.incrementAndGet(),
                    String.valueOf(step.index()), step.tool(), result));
            }
        } catch (Exception e) {
            log.error("SSE 对话失败", e);
            try {
                sink.accept(SseEvent.error(seq.incrementAndGet(),
                    String.valueOf(BaseCode.AGENT_UPSTREAM_ERROR.getCode()),
                    BaseCode.AGENT_UPSTREAM_ERROR.getMessage(), true));
            } catch (Exception ignored) {
                // 客户端已断开，忽略
            }
        }
    }

    @Operation(summary = "确认敏感操作", description = "携带 confirmId **真正执行**被挂起的操作（BL-AI-02：兼容 confirmToken 别名）")
    @PostMapping("/confirm")
    public Result<java.util.Map<String, Object>> confirm(@RequestBody Map<String, String> body) {
        Long userId = UserHolder.get();
        // 前端字段名 confirmId（AgentConfirmEvent），旧契约 confirmToken 一并兼容
        String token = body == null ? null
            : (body.get("confirmId") != null && !body.get("confirmId").isBlank()
                ? body.get("confirmId") : body.get("confirmToken"));
        // 评审 D-002：此前只 consume 令牌返回 true，从不执行任何操作——
        // 用户点"确认"后什么也没发生，属于功能性断链。
        String instruction = confirmTokenService.consumeAndGet(userId, token);
        if (instruction == null) {
            throw new BaseException(BaseCode.UNAUTHORIZED, "确认令牌无效或已过期");
        }
        // 用与 /chat 完全相同的规划+执行链路，保证确认后行为一致
        TwoPhasePlanner.Plan plan = planner.plan(instruction);
        java.util.List<String> results = new java.util.ArrayList<>();
        for (TwoPhasePlanner.PlanStep step : plan.steps()) {
            results.add(step.tool() + ": " + planner.execute(step, userId, instruction));
        }
        log.info("确认操作已执行 userId={} steps={}", userId, results.size());
        return Result.ok(java.util.Map.of(
            "executed", true,
            "instruction", instruction,
            "steps", results));
    }
}
