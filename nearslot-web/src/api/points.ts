/**
 * 签到与积分接口（FR-9 / ADR-029 / BL-FE-02）。
 *
 * 后端契约（SignController）：
 *   POST /api/v1/points/sign         签到（幂等：当天重复返回 fresh=false）
 *   GET  /api/v1/points/sign/status  状态（signedToday/continuousDays/monthSignedDays/balance）
 *   GET  /api/v1/points/balance      余额
 *   GET  /api/v1/points/logs         流水（PageResult）
 *
 * 实测契约记录：logs 后端返回 PageResult<PointsLog>（PageResult 形状，与
 * comments 同款——裸数组契约分裂教训后统一以实测为准）。
 */
import http from "@/utils/request";

export interface SignStatus {
  signedToday: boolean;
  continuousDays: number;
  monthSignedDays: number;
  balance: number;
}

export interface SignResult {
  fresh: boolean;
  continuousDays: number;
  points: number;
  balance: number;
}

export function signToday(): Promise<SignResult> {
  return http.post<SignResult>("/points/sign");
}

export function fetchSignStatus(): Promise<SignStatus> {
  return http.get<SignStatus>("/points/sign/status");
}

export function fetchBalance(): Promise<number> {
  return http.get<number>("/points/balance");
}

export interface PointsLogItem {
  id: string;
  userId: string;
  /** 正=获得 负=消耗（后端字段 changeAmount） */
  changeAmount: number;
  /** 变动后余额 */
  balanceAfter: number;
  /** SIGN / ORDER / ADMIN / REFUND */
  source: string;
  remark: string | null;
  createdAt: string;
}

export interface PointsLogPage {
  items: PointsLogItem[];
  total: number;
}

export function fetchPointsLogs(page = 1, size = 20): Promise<PointsLogPage> {
  return http.get<PointsLogPage>("/points/logs", { params: { page, size } });
}
