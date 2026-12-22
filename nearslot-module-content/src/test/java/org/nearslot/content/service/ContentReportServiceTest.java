package org.nearslot.content.service;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.content.entity.Blog;
import org.nearslot.content.entity.ContentReport;
import org.nearslot.content.mapper.AppointmentReviewMapper;
import org.nearslot.content.mapper.BlogCommentMapper;
import org.nearslot.content.mapper.BlogMapper;
import org.nearslot.content.mapper.ContentReportMapper;
import org.nearslot.framework.security.SensitiveWordFilter;
import org.springframework.dao.DuplicateKeyException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 内容举报服务测试（BL-CONTENT-03）。
 *
 * 锁死语义：幂等（DuplicateKey → false 应答）/ 目标存在性 / 理由枚举 /
 * 敏感词闸作用于举报理由 / CAS 处理（PENDING 才能流转）。
 */
class ContentReportServiceTest {

    private ContentReportMapper reportMapper;
    private BlogMapper blogMapper;
    private BlogCommentMapper commentMapper;
    private AppointmentReviewMapper reviewMapper;
    private org.nearslot.common.api.TechnicianRatingUpdater ratingUpdater;
    private ContentReportService service;

    @BeforeEach
    void setUp() throws Exception {
        reportMapper = mock(ContentReportMapper.class);
        blogMapper = mock(BlogMapper.class);
        commentMapper = mock(BlogCommentMapper.class);
        reviewMapper = mock(AppointmentReviewMapper.class);
        ratingUpdater = mock(org.nearslot.common.api.TechnicianRatingUpdater.class);
        // 生产等价：显式加载 classpath 词库（纯单测不执行 @PostConstruct）
        SensitiveWordFilter filter = new SensitiveWordFilter();
        java.lang.reflect.Field path = SensitiveWordFilter.class.getDeclaredField("wordsPath");
        path.setAccessible(true);
        path.set(filter, "sensitive-words.txt");
        java.lang.reflect.Method init = SensitiveWordFilter.class.getDeclaredMethod("loadWords");
        init.setAccessible(true);
        init.invoke(filter);
        service = new ContentReportService(reportMapper, blogMapper, commentMapper, reviewMapper,
            filter, ratingUpdater);
    }

    @Test
    @DisplayName("report: 正常提交 → true")
    void reportInserts() {
        when(reportMapper.insert(any(ContentReport.class))).thenReturn(1);
        when(blogMapper.selectById(5001L)).thenReturn(new org.nearslot.content.entity.Blog());

        assertTrue(service.report(1001L, "blog", 5001L, "spam", "垃圾广告"));
        verify(reportMapper).insert(argThat((ContentReport r) ->
            "PENDING".equals(r.getStatus()) && r.getId() != null));
    }

    @Test
    @DisplayName("report: 重复举报（唯一键冲突）→ false 幂等应答")
    void duplicateReportIdempotent() {
        when(reportMapper.insert(any(ContentReport.class)))
            .thenThrow(new DuplicateKeyException("uk_report_once"));
        when(blogMapper.selectById(5001L)).thenReturn(new org.nearslot.content.entity.Blog());

        assertFalse(service.report(1001L, "blog", 5001L, "spam", "x"));
    }

    @Test
    @DisplayName("report: 目标不存在 → 40401")
    void missingTargetRejected() {
        when(blogMapper.selectById(anyLong())).thenReturn(null);
        BaseException ex = assertThrows(BaseException.class,
            () -> service.report(1001L, "blog", 999999L, "spam", "x"));
        assertEquals(BaseCode.NOT_FOUND, ex.getCode());
    }

    @Test
    @DisplayName("report: 非法 targetType/reason → 40001")
    void invalidEnumRejected() {
        assertThrows(BaseException.class,
            () -> service.report(1001L, "hacker", 1L, "spam", "x"));
        assertThrows(BaseException.class,
            () -> service.report(1001L, "blog", 1L, "hacker", "x"));
    }

    @Test
    @DisplayName("report: 举报理由含敏感词 → 40001（举报本身也是 UGC）")
    void sensitiveReasonRejected() {
        when(blogMapper.selectById(5001L)).thenReturn(new org.nearslot.content.entity.Blog());
        BaseException ex = assertThrows(BaseException.class,
            () -> service.report(1001L, "blog", 5001L, "spam", "这是赌博相关内容"));
        assertEquals(BaseCode.BAD_REQUEST, ex.getCode());
    }

    @Test
    @DisplayName("resolve: 非 PENDING 状态 → 40401（CAS 防并发双处理）")
    void resolveCasOnlyPending() {
        when(reportMapper.selectById(9001L)).thenReturn(pendingReport("blog", 5001L));
        when(reviewMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(0);
        BaseException ex = assertThrows(BaseException.class,
            () -> service.resolve(1003L, 9001L, "RESOLVED"));
        assertEquals(BaseCode.NOT_FOUND, ex.getCode());
    }

    private ContentReport pendingReport(String targetType, Long targetId) {
        ContentReport r = new ContentReport();
        r.setId(9001L);
        r.setReporterId(1001L);
        r.setTargetType(targetType);
        r.setTargetId(targetId);
        r.setReason("spam");
        r.setStatus("PENDING");
        return r;
    }

    @Test
    @DisplayName("BL-CONTENT-03 takedown：RESOLVED → blog 下架（status 1→2，CAS）")
    void resolvedTakesDownBlog() throws Exception {
        ContentReport r = pendingReport("blog", 5001L);
        when(reportMapper.selectById(9001L)).thenReturn(r);
        when(reportMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);
        when(blogMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);
        when(reviewMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);

        service.resolve(1003L, 9001L, "RESOLVED");

        // 目标下架走 blogMapper.update（status 1→2）；工单流转 RESOLVED
        verify(blogMapper).update(isNull(), any(UpdateWrapper.class));
        verify(reportMapper).update(isNull(), any(UpdateWrapper.class));
    }

    @Test
    @DisplayName("takedown：DISMISSED 驳回不下架目标")
    void dismissedDoesNotTakeDown() {
        ContentReport r = pendingReport("blog", 5001L);
        when(reportMapper.selectById(9001L)).thenReturn(r);
        when(reportMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);

        service.resolve(1003L, 9001L, "DISMISSED");
        verify(blogMapper, never()).update(isNull(), any(UpdateWrapper.class));
    }

    @Test
    @DisplayName("审计修复：违规评价下架（CAS 1→2 成功）后必须同步回滚技师评分聚合")
    void resolvedReviewTakedownRevertsRating() {
        ContentReport r = pendingReport("review", 6001L);
        when(reportMapper.selectById(9001L)).thenReturn(r);
        when(reportMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);
        var review = new org.nearslot.content.entity.AppointmentReview();
        review.setId(6001L);
        review.setTechnicianId(2001L);
        review.setRating(5);
        review.setStatus(1);
        when(reviewMapper.selectById(6001L)).thenReturn(review);
        when(reviewMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);

        service.resolve(1003L, 9001L, "RESOLVED");

        verify(reviewMapper).update(isNull(), any(UpdateWrapper.class));
        verify(ratingUpdater).revertRating(2001L, 5);
    }

    @Test
    @DisplayName("审计修复：评价已被作者先行撤回（CAS 0 行）→ 不重复回滚评分")
    void alreadyRemovedReviewDoesNotRevertTwice() {
        ContentReport r = pendingReport("review", 6002L);
        when(reportMapper.selectById(9001L)).thenReturn(r);
        when(reportMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);
        var review = new org.nearslot.content.entity.AppointmentReview();
        review.setId(6002L);
        review.setTechnicianId(2001L);
        review.setRating(4);
        review.setStatus(2);
        when(reviewMapper.selectById(6002L)).thenReturn(review);
        when(reviewMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(0);

        service.resolve(1003L, 9001L, "RESOLVED");

        verify(ratingUpdater, never()).revertRating(anyLong(), anyInt());
    }

    @Test
    @DisplayName("审计修复：评分回滚失败时异常上抛（事务整体回滚，工单保持可重试）")
    void revertFailurePropagatesForRollback() {
        ContentReport r = pendingReport("review", 6003L);
        when(reportMapper.selectById(9001L)).thenReturn(r);
        when(reportMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);
        var review = new org.nearslot.content.entity.AppointmentReview();
        review.setId(6003L);
        review.setTechnicianId(2001L);
        review.setRating(3);
        review.setStatus(1);
        when(reviewMapper.selectById(6003L)).thenReturn(review);
        when(reviewMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);
        doThrow(new IllegalStateException("aggregate failed")).when(ratingUpdater).revertRating(2001L, 3);

        assertThrows(IllegalStateException.class, () -> service.resolve(1003L, 9001L, "RESOLVED"));
    }

    @Test
    @DisplayName("审计修复：违规评论下架后同步扣减笔记评论计数")
    void resolvedCommentTakedownDecrementsCount() {
        ContentReport r = pendingReport("comment", 7001L);
        when(reportMapper.selectById(9001L)).thenReturn(r);
        when(reportMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);
        var comment = new org.nearslot.content.entity.BlogComment();
        comment.setId(7001L);
        comment.setBlogId(5001L);
        comment.setStatus(1);
        when(commentMapper.selectById(7001L)).thenReturn(comment);
        when(commentMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);

        service.resolve(1003L, 9001L, "RESOLVED");

        verify(blogMapper).update(isNull(), any(UpdateWrapper.class));
    }
}
