package org.nearslot.content.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import org.nearslot.framework.mybatis.BaseEntity;

import java.time.LocalDateTime;

/**
 * 内容举报工单（BL-CONTENT-03 / FR-7 / FR-12）。
 *
 * 举报是运营处理的工单而非直接下架——下架走管理端人工判定，保留申诉轨迹。
 * 幂等：同一用户对同一对象重复举报由唯一键 uk_report_once 兜底。
 * 状态流转：PENDING → RESOLVED（已处理）/ DISMISSED（驳回）。
 */
@Data
@TableName("content_report")
public class ContentReport extends BaseEntity {

    @TableId(type = IdType.INPUT)
    private Long id;
    /** 举报人。 */
    private Long reporterId;
    /** blog/comment/review。 */
    private String targetType;
    /** 被举报对象 ID。 */
    private Long targetId;
    /** spam/porn/abuse/illegal/other。 */
    private String reason;
    /** 举报补充说明。 */
    private String detail;
    /** PENDING/RESOLVED/DISMISSED。 */
    private String status;
    /** 处理人（管理端）。 */
    private Long handledBy;
    private LocalDateTime handledAt;
}
