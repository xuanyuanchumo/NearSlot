-- 站内消息/通知中心（BL-OPS-02 / FR-13 / BL-REVIEW-04）
--
-- 设计要点：
-- 1. 通知是**展示性数据**：写走当前库（通知随用户主库），不做分片；读多写少，
--    unread_count 用冗余列原子增减（与 ADR-028 计数约定一致），禁 COUNT；
-- 2. 事件源（本轮接入）：商家回复评价（BL-REVIEW-04）；笔记点赞/评论/关注由
--    content 模块同一服务写入（NotifyService.notify 一处入口）；
-- 3. type 取值留扩展：reply / like / comment / follow / system；
-- 4. 幂等守卫按 ADR-032：information_schema + PREPARE，schema 用 DATABASE()。
USE nearslot;

CREATE TABLE IF NOT EXISTS user_notification (
  id BIGINT PRIMARY KEY COMMENT '雪花ID',
  user_id BIGINT NOT NULL COMMENT '接收人',
  type VARCHAR(16) NOT NULL DEFAULT 'system' COMMENT 'reply/like/comment/follow/system',
  title VARCHAR(128) NOT NULL DEFAULT '',
  content VARCHAR(512) NOT NULL DEFAULT '',
  ref_id BIGINT NULL COMMENT '关联业务ID（评价/笔记/评论）',
  is_read TINYINT NOT NULL DEFAULT 0 COMMENT '0未读 1已读',
  unread_count INT NOT NULL DEFAULT 0 COMMENT '未读冗余计数（与 is_read 配合，禁 COUNT）',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_notify_user (user_id, is_read, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='站内通知';
