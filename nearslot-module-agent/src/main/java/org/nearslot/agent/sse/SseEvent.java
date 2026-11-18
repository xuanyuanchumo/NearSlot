package org.nearslot.agent.sse;

import java.util.List;
import java.util.Map;

/**
 * SSE 事件契约（FR-5.2 / ADR-023 / BL-AI-02）。
 *
 * 五类事件，前端按 event 字段分发：
 *   meta     - 会话元信息（conversationId）
 *   plan     - 两阶段规划的 PLAN 产物（待执行步骤，只读展示）
 *   progress - 工具调用进度（tool/status）
 *   confirm  - 敏感操作二次确认（TTL 300s）
 *   error    - 错误（code/message/retryable）
 *
 * 设计原则：事件体扁平 JSON，避免前端深层解析；
 * 每个事件带 seq，便于断线重连时按 Last-Event-ID 续传。
 *
 * BL-AI-02 契约对齐（2026-11-19）：此前的 emitter.send(SseEvent) 会把整个 record
 * 序列化成裸 data JSON —— 帧里没有 `event:` 行、没有 `id:` 行、data 里没有顶层
 * `type` 字段，前端解析器按 SSE 标准分发时全部事件落到 default 分支被丢弃
 * （backlog BL-AI-02「前端收不到任何事件」）。修复：payload 显式带顶层 type，
 * 发送时用 emitter.send(event(), String.valueOf(seq()), payload) 三参形态，
 * 帧即含 event:/id: 行，与 docs/api/design.md §7 及前端 sse.ts 解析器逐字对齐。
 */
public record SseEvent(String event, long seq, Map<String, Object> data) {

    /** 发送用 payload：data 顶层带 type（前端 normalizeEvent 优先读 record.type）。 */
    public Map<String, Object> payload() {
        java.util.Map<String, Object> merged = new java.util.LinkedHashMap<>(data);
        merged.put("type", event);
        merged.put("seq", seq);
        return merged;
    }

    public static SseEvent of(String event, long seq, Map<String, Object> data) {
        return new SseEvent(event, seq, data);
    }

    public static SseEvent meta(long seq, String conversationId) {
        return of("meta", seq, Map.of("conversationId", conversationId));
    }

    public static SseEvent plan(long seq, List<String> steps) {
        return of("plan", seq, Map.of("steps", steps));
    }

    /** BL-AI-02：与前端 AgentPlanEvent{round, tasks[{id,description,toolName,status}]} 对齐。 */
    public static SseEvent plan(long seq, int round, List<Map<String, Object>> tasks) {
        return of("plan", seq, Map.of("round", round, "tasks", tasks));
    }

    public static SseEvent progress(long seq, String tool, String status) {
        return of("progress", seq, Map.of("tool", tool, "status", status));
    }

    /** BL-AI-02：与前端 AgentProgressEvent{step{taskId,toolName,status}, message} 对齐。 */
    public static SseEvent progress(long seq, String taskId, String toolName, String message) {
        return of("progress", seq, Map.of(
            "step", Map.of("taskId", taskId, "toolName", toolName, "status", "COMPLETED"),
            "message", message));
    }

    public static SseEvent confirm(long seq, String token, String summary, int ttlSeconds) {
        return of("confirm", seq, Map.of(
            "confirmToken", token, "summary", summary, "ttlSeconds", ttlSeconds));
    }

    public static SseEvent error(long seq, String code, String message, boolean retryable) {
        return of("error", seq, Map.of(
            "code", code, "message", message, "retryable", retryable));
    }
}
