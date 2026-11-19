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

    /** 管理端：处理工单（CAS：只有 PENDING 才能流转，防并发双处理）。 */
    public void resolve(Long handledBy, Long reportId, String action) {
        if (!"RESOLVED".equals(action) && !"DISMISSED".equals(action)) {
            throw new BaseException(BaseCode.BAD_REQUEST, "不支持的处置动作");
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
        log.info("举报工单已处理 reportId={} action={} by={}", reportId, action, handledBy);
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
