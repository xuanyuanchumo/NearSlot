package org.nearslot.content.controller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.common.context.UserHolder;
import org.nearslot.common.page.PageResult;
import org.nearslot.content.service.ReviewService;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 评价控制器分页夹取与参数透传单测（审计修复：size=0 除零 / 超大页）。 */
class ReviewControllerPagingTest {

    private ReviewService service;
    private ReviewController controller;

    @BeforeEach
    void setUp() {
        service = mock(ReviewService.class);
        controller = new ReviewController(service);
        UserHolder.set(1001L);
    }

    @AfterEach
    void tearDown() {
        UserHolder.clear();
    }

    @Test
    @DisplayName("技师评价列表：page<1 归 1、size 缺省 10、size>50 夹到 50")
    void byTechnicianNormalizesPaging() {
        PageResult<Map<String, Object>> empty = PageResult.empty(1, 10);
        when(service.listByTechnician(eq(1001L), eq(2001L), anyLong(), anyLong())).thenReturn(empty);

        controller.byTechnician(2001L, null, null);
        controller.byTechnician(2001L, -3L, 0L);
        // 两次调用都归一为 (1,10)
        verify(service, times(2)).listByTechnician(1001L, 2001L, 1L, 10L);

        controller.byTechnician(2001L, 2L, 999L);
        verify(service).listByTechnician(1001L, 2001L, 2L, 50L);
    }

    @Test
    @DisplayName("店铺列表 / 我的评价同样做分页夹取")
    void byShopAndMineNormalizePaging() {
        when(service.listByShop(eq(1001L), eq(5001L), anyLong(), anyLong())).thenReturn(PageResult.empty(1, 10));
        when(service.mine(eq(1001L), anyLong(), anyLong())).thenReturn(PageResult.empty(1, 10));

        controller.byShop(5001L, 0L, 500L);
        verify(service).listByShop(1001L, 5001L, 1L, 50L);

        controller.mine(null, null);
        verify(service).mine(1001L, 1L, 10L);
    }

    @Test
    @DisplayName("撤回 / 回复：透传当前用户与角色/店铺上下文")
    void deleteAndReplyForwardContext() {
        UserHolder.setRole("MERCHANT");
        UserHolder.setShopId(5001L);

        assertDoesNotThrow(() -> controller.delete(9001L));
        verify(service).delete(1001L, 9001L);

        ReviewController.ReplyRequest reply = new ReviewController.ReplyRequest();
        reply.setReply("感谢");
        assertDoesNotThrow(() -> controller.reply(9001L, reply));
        verify(service).reply(1001L, "MERCHANT", 5001L, 9001L, "感谢");
    }

    @Test
    @DisplayName("评分概况：公开透传技师 ID")
    void statForwards() {
        when(service.statOfTechnician(2001L)).thenReturn(Map.of("count", 1));
        assertEquals(1, controller.statOfTechnician(2001L).getData().get("count"));
    }
}
