/** AI 助手接口（SSE 流式对话在 utils/sse.ts 中处理） */
import http from "@/utils/request";

export interface ConfirmDecisionPayload {
  conversationId: string;
  confirmId: string;
  /** true = 批准执行，false = 拒绝 */
  approved: boolean;
  reason?: string;
}

/**
 * 审批决策（BL-AI-02 契约对齐）：后端端点为 POST /api/v1/agent/confirm，
 * body 携带 confirmId + approved；approved=false 时后端按拒绝处理（令牌作废）。
 */
export function submitConfirmDecision(payload: ConfirmDecisionPayload): Promise<void> {
  return http.post<void>(`/agent/confirm`, {
    confirmId: payload.confirmId,
    approved: payload.approved,
    reason: payload.reason,
  });
}
