/** AI 助手接口（SSE 流式对话在 utils/sse.ts 中处理） */
import http from "@/utils/request";

export interface ConfirmDecisionPayload {
  conversationId: string;
  confirmId: string;
  /** true = 批准执行，false = 拒绝 */
  approved: boolean;
  reason?: string;
}

/** 后端 /agent/confirm 的响应（BL-AI-03：拒绝语义必须可区分） */
export interface ConfirmDecisionResult {
  /** 是否真正执行了被挂起的操作；用户拒绝时为 false */
  executed: boolean;
  approved: boolean;
  /** 被挂起的原始指令（用于审计/回显） */
  instruction?: string;
  /** 每步工具执行结果文本（仅批准时有值） */
  steps?: string[];
}

/**
 * 审批决策（BL-AI-02 契约对齐）：后端端点为 POST /api/v1/agent/confirm，
 * body 携带 confirmId + approved；approved=false 时后端按拒绝处理（令牌作废且不执行）。
 */
export function submitConfirmDecision(
  payload: ConfirmDecisionPayload,
): Promise<ConfirmDecisionResult> {
  return http.post<ConfirmDecisionResult>(`/agent/confirm`, {
    confirmId: payload.confirmId,
    approved: payload.approved,
    reason: payload.reason,
  });
}
