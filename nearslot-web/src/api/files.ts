/**
 * 文件上传（FR-11 / BL-FE-01）。
 *
 * 后端契约（FileController，docs/api/design.md §7.5）：
 *   POST /api/v1/files  multipart/form-data，字段名 file
 *   ->  { key, url }   url 由后端 nearslot.storage.public-base-url 配置拼装
 *
 * 安全闸在后端实现层（ADR-031）：扩展名白名单 / 文件头魔数 / 大小上限 / 路径防护。
 * 前端只做体验层预检（大小提示），不做第二套校验口径（避免双口径漂移）。
 */
import http from "@/utils/request";

export interface UploadResult {
  /** 落盘 key（日期目录 + 雪花 id + 规范化扩展名） */
  key: string;
  /** 对外访问 url */
  url: string;
}

const MAX_UPLOAD_MB = 5;

export async function uploadImage(file: File): Promise<UploadResult> {
  if (!file.type.startsWith("image/")) {
    throw new Error("仅支持图片文件");
  }
  if (file.size > MAX_UPLOAD_MB * 1024 * 1024) {
    throw new Error(`图片不能超过 ${MAX_UPLOAD_MB}MB`);
  }
  const form = new FormData();
  form.append("file", file);
  // 上传走原始 axios 实例（返回体是 Result 包装，与 http 相同拦截器解包）
  return http.post<UploadResult>("/files", form, {
    headers: { "Content-Type": "multipart/form-data" },
  });
}

/** 把逗号分隔的 images 字段转成可展示的 url 数组 */
export function imageUrls(images: string | null | undefined): string[] {
  if (!images) return [];
  return images.split(",").map((s) => s.trim()).filter(Boolean);
}
