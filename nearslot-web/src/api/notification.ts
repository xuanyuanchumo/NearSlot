/**
 * 站内通知接口（BL-OPS-02 / FR-13）。
 *
 * 后端契约（NotificationController，全部需登录）：
 *   GET    /api/v1/notifications           列表（page/size）
 *   GET    /api/v1/notifications/unread-count
 *   POST   /api/v1/notifications/{id}/read
 *   POST   /api/v1/notifications/read-all
 */
import http from "@/utils/request";

export interface NotificationItem {
  id: string;
  type: string;
  title: string;
  content: string;
  refId: string;
  isRead: boolean;
}

export function fetchNotifications(page = 1, size = 20): Promise<NotificationItem[]> {
  return http.get<NotificationItem[]>("/notifications", { params: { page, size } });
}

export function fetchUnreadCount(): Promise<number> {
  return http.get<number>("/notifications/unread-count");
}

export function markRead(id: string): Promise<void> {
  return http.post<void>(`/notifications/${id}/read`);
}

export function markAllRead(): Promise<void> {
  return http.post<void>("/notifications/read-all");
}
