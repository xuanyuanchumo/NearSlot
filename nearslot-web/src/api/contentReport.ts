/**
 * UGC 举报工单接口（BL-CONTENT-03 / BL-REVIEW-03 / FR-7 / FR-12）。
 *
 * 后端契约（ContentReportController）：
 *   POST /api/v1/reports                      提交举报（幂等：重复返回 false）
 *   GET  /api/v1/reports/mine                 我的举报记录（登录用户）
 *   GET  /api/v1/reports/pending              待处理工单（PLATFORM 专属）
 *   POST /api/v1/reports/{id}/resolve         处理工单（PLATFORM 专属）
 */
import http from "@/utils/request";

export type ReportTargetType = "blog" | "comment" | "review";
export type ReportReason = "spam" | "porn" | "abuse" | "illegal" | "other";
export type ReportStatus = "PENDING" | "RESOLVED" | "DISMISSED";
export type ResolveAction = "RESOLVED" | "DISMISSED";

export interface ReportRequest {
  targetType: ReportTargetType;
  targetId: string;
  reason: ReportReason;
  detail?: string;
}

export interface ReportItem {
  id: string;
  targetType: ReportTargetType;
  targetId: string;
  reason: ReportReason;
  status?: ReportStatus;
  detail?: string;
  reporterId?: string;
}

export const REPORT_REASON_LABELS: Record<ReportReason, string> = {
  spam: "垃圾广告",
  porn: "色情低俗",
  abuse: "人身攻击",
  illegal: "违法违规",
  other: "其它问题",
};

export const TARGET_TYPE_LABELS: Record<ReportTargetType, string> = {
  blog: "社区笔记",
  comment: "评论",
  review: "服务评价",
};

export function submitReport(req: ReportRequest): Promise<boolean> {
  return http.post<boolean>("/reports", req);
}

export function fetchMyReports(): Promise<ReportItem[]> {
  return http.get<ReportItem[]>("/reports/mine");
}

export function fetchPendingReports(): Promise<ReportItem[]> {
  return http.get<ReportItem[]>("/reports/pending");
}

export function resolveReport(id: string, action: ResolveAction): Promise<void> {
  return http.post<void>(`/reports/${encodeURIComponent(id)}/resolve`, null, {
    params: { action },
  });
}
