package org.nearslot.content.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import org.nearslot.framework.mybatis.BaseEntity;

/**
 * 站内通知（BL-OPS-02 / FR-13）。
 *
 * 通知是展示性数据：unread_count 冗余计数随 is_read 原子增减（禁 COUNT），
 * 查询走 (user_id, is_read, id) 索引。type 留扩展：reply/like/comment/follow/system。
 */
@Data
@TableName("user_notification")
public class UserNotification extends BaseEntity {
    @TableId(type = IdType.INPUT)
    private Long id;
    /** 接收人。 */
    private Long userId;
    /** reply/like/comment/follow/system。 */
    private String type;
    private String title;
    private String content;
    /** 关联业务 ID（评价/笔记/评论），用于前端跳转。 */
    private Long refId;
    /** 0 未读 / 1 已读。 */
    private Integer isRead;
}
