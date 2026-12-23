/**
 * 商家经营报表接口（BL-OPS-01 / FR-14）。
 *
 * 后端契约（ReportController，MERCHANT/PLATFORM）：
 *   GET /api/v1/admin/reports/summary           概览
 *   GET /api/v1/admin/reports/daily-trend       近 N 日趋势（缺数据日补零）
 *
 * 口径（ReportService）：收入只含 CONFIRMED+DONE；MERCHANT 本店 / PLATFORM 全量。
 */
import http from "@/utils/request";

export interface ReportSummary {
  /** 后端 ADR-012 精度双保险：聚合数字串化返回（json-bigint 解析后为 string） */
  todayOrders: number | string;
  weekOrders: number | string;
  todayRevenueCent: number | string;
  weekRevenueCent: number | string;
  /** 状态码 -> 条数（1待支付 2已确认 3已取消 4已完成 5已退款） */
  statusDistribution: Record<string, number | string>;
}

export interface TrendPoint {
  date: string;
  orders: number | string;
  revenueCent: number | string;
}

export function fetchSummary(): Promise<ReportSummary> {
  return http.get<ReportSummary>("/admin/reports/summary");
}

export function fetchDailyTrend(days = 7): Promise<TrendPoint[]> {
  return http.get<TrendPoint[]>("/admin/reports/daily-trend", { params: { days } });
}
