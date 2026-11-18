/**
 * 评价接口（FR-12 / BL-FE-01）。
 *
 * 后端契约（ReviewController）：
 *   POST /api/v1/reviews           提交（仅本人已完成订单可评，一单一评）
 *   DELETE /api/v1/reviews/{id}    撤回（回滚技师评分聚合）
 *   GET  /api/v1/reviews/shops/{shopId}   店铺评价列表（公开）
 *   GET  /api/v1/reviews/technicians/{id} 技师评价列表（公开）
 */
import http from "@/utils/request";

export interface ReviewSubmitPayload {
  orderId: string;
  /** 1-5（后端校验 40001 越界） */
  rating: number;
  content?: string;
  /** 逗号分隔的图片 url（上传接口产出） */
  images?: string;
  anonymous?: boolean;
}

export function submitReview(payload: ReviewSubmitPayload): Promise<string> {
  return http.post<string>("/reviews", payload);
}

export function withdrawReview(id: string): Promise<void> {
  return http.delete<void>(`/reviews/${id}`);
}

export interface ShopReviewItem {
  id: string;
  orderId: string;
  rating: number;
  content: string | null;
  images: string | null;
  reply: string | null;
  createdAt: string;
  userName: string | null;
}

export interface ShopReviewPage {
  items: ShopReviewItem[];
  total: number;
}

export function fetchShopReviews(
  shopId: string,
  page = 1,
  size = 10,
): Promise<ShopReviewPage> {
  return http.get<ShopReviewPage>(`/reviews/shops/${shopId}`, {
    params: { page, size },
  });
}
