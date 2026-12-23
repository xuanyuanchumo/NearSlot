package org.nearslot.content.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.content.entity.ContentReport;
import org.nearslot.content.mapper.ContentReportMapper;
import org.nearslot.framework.id.IdGenerator;
import org.nearslot.framework.security.SensitiveWordFilter;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 内容举报服务（BL-CONTENT-03 / FR-7 / FR-12）。
 *
 * 设计：
 * - 举报是**工单**而非直接下架：提交后进 PENDING 队列，人工判定属管理端职责；
 * - 幂等：同一用户对同一对象重复举报由 uk_report_once 兜底，转成"已提交"业务应答；
 * - 目标存在性校验：blog/comment/review 三种 targetType 分别校验（防伪造举报淹没队列）；
 * - 举报理由也过敏感词闸（举报内容本身也是 UGC）；
 * - 重复举报提示但**不抛错转 500**——举报人的动作已完成。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ContentReportService {

    private static final Set<String> TARGET_TYPES = Set.of("blog", "comment", "review");
    private static final Set<String> REASONS = Set.of("spam", "porn", "abuse", "illegal", "other");

    private final ContentReportMapper reportMapper;
    private final org.nearslot.content.mapper.BlogMapper blogMapper;
    private final org.nearslot.content.mapper.BlogCommentMapper commentMapper;
    private final org.nearslot.content.mapper.AppointmentReviewMapper reviewMapper;
    private final SensitiveWordFilter sensitiveWordFilter;
    /** 违规评价下架后需同步回滚技师评分聚合（评分必须与有效评价集合一致）。 */
    private final org.nearslot.common.api.TechnicianRatingUpdater ratingUpdater;

    /**
     * 提交举报。
     *
     * @return true=本次提交成功 false=重复举报（已提交过）
     */
    public boolean report(Long reporterId, String targetType, Long targetId,
                          String reason, String detail) {
        if (reporterId == null) {
            throw new BaseException(BaseCode.UNAUTHORIZED, "请先登录");
        }
        if (!TARGET_TYPES.contains(targetType)) {
            throw new BaseException(BaseCode.BAD_REQUEST, "不支持的举报对象类型");
        }
        if (!REASONS.contains(reason)) {
            throw new BaseException(BaseCode.BAD_REQUEST, "不支持的举报理由");
        }
        // 举报理由本身是 UGC，过敏感词闸
        var hits = sensitiveWordFilter.findHits(detail);
        if (!hits.isEmpty()) {
            throw new BaseException(BaseCode.BAD_REQUEST, "举报说明包含违规词汇，请修改后重试");
        }
        // 目标存在性校验（防伪造举报）
        if (!targetExists(targetType, targetId)) {
            throw new BaseException(BaseCode.NOT_FOUND, "被举报对象不存在");
        }
        ContentReport r = new ContentReport();
        r.setId(IdGenerator.nextId());
        r.setReporterId(reporterId);
        r.setTargetType(targetType);
        r.setTargetId(targetId);
        r.setReason(reason);
        r.setDetail(detail == null ? "" : detail);
        r.setStatus("PENDING");
        try {
            reportMapper.insert(r);
            log.info("举报已提交 reporter={} target={}/{} reason={}", reporterId, targetType, targetId, reason);
            return true;
        } catch (DuplicateKeyException e) {
            // uk_report_once：同一用户对同一对象已举报——幂等应答
            log.info("重复举报（幂等应答）reporter={} target={}/{}", reporterId, targetType, targetId);
            return false;
        }
    }

    /** 我的举报记录（按 id 倒序）。 */
    public List<Map<String, Object>> listMine(Long userId) {
        List<ContentReport> rows = reportMapper.selectList(
            new QueryWrapper<ContentReport>()
                .eq("reporter_id", userId)
                .orderByDesc("id"));
        return rows.stream().map(r -> {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", String.valueOf(r.getId()));
            m.put("targetType", r.getTargetType());
            m.put("targetId", String.valueOf(r.getTargetId()));
            m.put("reason", r.getReason());
            m.put("status", r.getStatus());
            return m;
        }).toList();
    }

    /** 管理端：待处理工单列表（PLATFORM 角色，Controller 层鉴权）。 */
    public List<Map<String, Object>> listPending() {
        List<ContentReport> rows = reportMapper.selectList(
            new QueryWrapper<ContentReport>()
                .eq("status", "PENDING")
                .orderByDesc("id"));
        return rows.stream().map(r -> {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", String.valueOf(r.getId()));
            m.put("targetType", r.getTargetType());
            m.put("targetId", String.valueOf(r.getTargetId()));
            m.put("reason", r.getReason());
            m.put("detail", r.getDetail());
            m.put("reporterId", String.valueOf(r.getReporterId()));
            return m;
        }).toList();
    }

    /**
     * 管理端：处理工单（CAS：只有 PENDING 才能流转，防并发双处理）。
     *
     * 事务闭环（审计修复）：此前先 CAS 改工单状态，再执行目标下架；若下架失败或评价
     * 下架后未回滚评分，工单已 RESOLVED 却未真正生效 / 技师评分与有效评价不一致。
     * 现在整体在一个事务内：目标下架或评分回滚任一失败 → 工单流转一并回滚，可重试。
     */
    @org.springframework.transaction.annotation.Transactional(rollbackFor = Exception.class)
    public void resolve(Long handledBy, Long reportId, String action) {
        if (!"RESOLVED".equals(action) && !"DISMISSED".equals(action)) {
            throw new BaseException(BaseCode.BAD_REQUEST, "不支持的处置动作");
        }
        ContentReport r = reportMapper.selectById(reportId);
        if (r == null) {
            throw new BaseException(BaseCode.NOT_FOUND, "工单不存在");
        }
        int affected = reportMapper.update(null,
            new UpdateWrapper<ContentReport>()
                .eq("id", reportId)
                .eq("status", "PENDING")
                .set("status", action)
                .set("handled_by", handledBy));
        if (affected == 0) {
            throw new BaseException(BaseCode.NOT_FOUND, "工单不存在或已被处理");
        }
        // BL-CONTENT-03：RESOLVED = 判定违规成立 → 对目标执行下架（CAS 条件更新）。
        // DISMISSED = 驳回（不处理目标）。下架是逻辑删除（与各对象自身语义一致）。
        if ("RESOLVED".equals(action)) {
            takedownTarget(r.getTargetType(), r.getTargetId());
        }
        log.info("举报工单已处理 reportId={} action={} by={}", reportId, action, handledBy);
    }

    /**
     * 下架被判定违规的目标（CAS：对象仍处于可visible状态才生效——
     * 若作者已自行删除/下架则 0 行，不报错（幂等收敛））。
     */
    private void takedownTarget(String targetType, Long targetId) {
        switch (targetType) {
            case "blog" -> {
                int affected = blogMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<org.nearslot.content.entity.Blog>()
                        .eq("id", targetId).eq("status", 1).set("status", 2));
                if (affected == 0) {
                    log.info("举报下架目标 blog 已不可见（幂等收敛）targetId={}", targetId);
                }
            }
            case "comment" -> {
                int affected = commentMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<org.nearslot.content.entity.BlogComment>()
                        .eq("id", targetId).eq("status", 1).set("status", 2));
                if (affected > 0) {
                    // 评论计数一致性：有效评论数减 1（与用户删除评论同一口径）
                    org.nearslot.content.entity.BlogComment c = commentMapper.selectById(targetId);
                    if (c != null && c.getBlogId() != null) {
                        blogMapper.update(null,
                            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<org.nearslot.content.entity.Blog>()
                                .eq("id", c.getBlogId())
                                .setSql("comments = GREATEST(comments - 1, 0)"));
                    }
                }
            }
            case "review" -> {
                // 先读评价取得技师与分值（仅当本次确实把 status 1→2 时才回滚聚合，
                // 避免作者已自行撤回时重复扣减）。
                org.nearslot.content.entity.AppointmentReview review = reviewMapper.selectById(targetId);
                int affected = reviewMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<org.nearslot.content.entity.AppointmentReview>()
                        .eq("id", targetId).eq("status", 1).set("status", 2));
                if (affected > 0 && review != null && review.getTechnicianId() != null
                    && review.getRating() != null) {
                    ratingUpdater.revertRating(review.getTechnicianId(), review.getRating());
                }
            }
            default -> { /* 不可达：TARGET_TYPES 已约束 */ }
        }
    }

    /** 目标存在性校验（三类对象分别查表）。 */
    private boolean targetExists(String targetType, Long targetId) {
        return switch (targetType) {
            case "blog" -> blogMapper.selectById(targetId) != null;
            case "comment" -> commentMapper.selectById(targetId) != null;
            case "review" -> reviewMapper.selectById(targetId) != null;
            default -> false;
        };
    }
}
