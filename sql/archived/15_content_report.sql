-- 内容举报（BL-CONTENT-03 第二批 / FR-7 / FR-12）
--
-- 设计要点：
-- 1. 举报是运营处理的**工单**而非直接下架（下架走管理端人工判定，保留申诉轨迹）；
-- 2. 三类可举报对象：blog（笔记）/ comment（评论）/ review（评价），target_type 区分；
-- 3. 幂等：同一用户对同一对象重复举报由唯一键兜底（防刷举报）；
-- 4. 状态流转：PENDING（待处理）→ RESOLVED（已处理）/ DISMISSED（驳回）；
--    人工判定属管理端职责（运营后台专项），本表只承载工单数据；
-- 5. 迁移框架双轨期：本文件同时作为 Flyway V15 的内容源（复制到 db/migration）。
USE nearslot;

CREATE TABLE IF NOT EXISTS content_report (
  id BIGINT PRIMARY KEY COMMENT '雪花ID',
  reporter_id BIGINT NOT NULL COMMENT '举报人',
  target_type VARCHAR(16) NOT NULL COMMENT 'blog/comment/review',
  target_id BIGINT NOT NULL COMMENT '被举报对象ID',
  reason VARCHAR(32) NOT NULL DEFAULT 'other' COMMENT 'spam/porn/abuse/illegal/other',
  detail VARCHAR(512) NOT NULL DEFAULT '' COMMENT '举报补充说明',
  status VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RESOLVED/DISMISSED',
  handled_by BIGINT NULL COMMENT '处理人（管理端）',
  handled_at DATETIME NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_report_once (reporter_id, target_type, target_id),
  KEY idx_report_status (status, id),
  KEY idx_report_target (target_type, target_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='内容举报工单';
