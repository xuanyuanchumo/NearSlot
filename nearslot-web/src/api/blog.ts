/**
 * 内容社区接口（FR-7 / BL-FE-02）。
 *
 * 后端契约（BlogController，docs/api/design.md §7.5）：
 *   GET  /api/v1/blogs/hot            热门笔记（liked 冗余列排序，需登录拿 isLiked）
 *   GET  /api/v1/blogs/{id}           笔记详情
 *   GET  /api/v1/blogs/mine           我的笔记
 *   GET  /api/v1/blogs/by-shop/{shopId} 店铺笔记
 *   POST /api/v1/blogs                发布（履约驱动：orderId 必须已完成）
 *   POST /api/v1/blogs/{id}/like      点赞（幂等）
 *   GET  /api/v1/blogs/{id}/comments  评论列表
 *   POST /api/v1/blogs/{id}/comments  发评论
 *
 * 契约要点（ADR-012）：雪花 ID 后端已串化为字符串（前端无需 json-bigint 处理 id）。
 */
import http from "@/utils/request";

export interface BlogItem {
  id: string;
  userId: string;
  shopId: string | null;
  title: string;
  content: string;
  images: string[];
  liked: number;
  comments: number;
  isLiked: boolean;
  createdAt: string;
}

export interface BlogPage {
  items: BlogItem[];
  total: number;
  page: number;
  size: number;
  pages: number;
}

export function fetchHotBlogs(page = 1, size = 10): Promise<BlogPage> {
  return http.get<BlogPage>("/blogs/hot", { params: { page, size } });
}

export function fetchBlogDetail(id: string): Promise<BlogItem> {
  return http.get<BlogItem>(`/blogs/${id}`);
}

export function fetchMyBlogs(page = 1, size = 10): Promise<BlogPage> {
  return http.get<BlogPage>("/blogs/mine", { params: { page, size } });
}

export function fetchShopBlogs(shopId: string, page = 1, size = 10): Promise<BlogPage> {
  return http.get<BlogPage>(`/blogs/by-shop/${shopId}`, { params: { page, size } });
}

export interface PublishPayload {
  orderId: string;
  title: string;
  content: string;
  images?: string;
}

export function publishBlog(payload: PublishPayload): Promise<string> {
  return http.post<string>("/blogs", payload);
}

/** 点赞（幂等）：true=本次生效 false=已点过 */
export function likeBlog(id: string): Promise<boolean> {
  return http.post<boolean>(`/blogs/${id}/like`);
}

export interface CommentItem {
  id: string;
  blogId: string;
  userId: string;
  parentId: string | null;
  content: string;
  createdAt: string;
}

/** 后端返回 PageResult 形状（items/total/page/size/pages）——与 2026-11-17「裸数组 vs PageResult」审计教训同类，契约以后端实测为准。 */
export interface CommentPage {
  items: CommentItem[];
  total: number;
}

export function fetchComments(id: string): Promise<CommentItem[]> {
  return http
    .get<CommentPage>(`/blogs/${id}/comments`)
    .then((page) => page.items ?? []);
}

export interface CommentPayload {
  content: string;
  parentId?: string;
}

export function addComment(id: string, payload: CommentPayload): Promise<string> {
  return http.post<string>(`/blogs/${id}/comments`, payload);
}
