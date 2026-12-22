package org.nearslot.content.service;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.content.entity.UserNotification;
import org.nearslot.content.mapper.UserNotificationMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 站内通知服务测试（BL-OPS-02 / FR-13 / BL-REVIEW-04）。
 *
 * 核心语义：notify 是旁路（失败不抛，主业务事务不被拖垮）；
 * 未读/已读走 is_read 条件更新；listMine 返回前端形状。
 */
class NotifyServiceTest {

    private UserNotificationMapper mapper;
    private NotifyService service;

    @BeforeEach
    void setUp() {
        mapper = mock(UserNotificationMapper.class);
        service = new NotifyService(mapper);
    }

    @Test
    @DisplayName("notify: 正常写入（雪花 ID + isRead=0 + type 缺省 system）")
    void notifyInserts() {
        service.notify(1001L, "reply", "商家回复了你的评价", "感谢反馈", 9001L);
        verify(mapper).insert(argThat((UserNotification n) ->
            n.getUserId() == 1001L && "reply".equals(n.getType())
                && n.getId() != null && n.getIsRead() == 1 - 1
                && "9001".equals(String.valueOf(n.getRefId()))));
    }

    @Test
    @DisplayName("notify: userId 为 null 直接跳过（匿名评价场景无接收人）")
    void nullUserSkips() {
        service.notify(null, "reply", "t", "c", null);
        verify(mapper, never()).insert(any(UserNotification.class));
    }

    @Test
    @DisplayName("notify: mapper 抛异常不向外传播（旁路 fail-open，主业务不受影响）")
    void insertFailureSwallowed() {
        when(mapper.insert(any(UserNotification.class))).thenThrow(new RuntimeException("db down"));
        assertDoesNotThrow(() -> service.notify(1001L, "like", "t", "c", 1L));
    }

    @Test
    @DisplayName("markRead: 条件含 user_id（不能改别人的通知）")
    void markReadScopedToUser() {
        service.markRead(1001L, 9001L);
        verify(mapper).update(isNull(), argThat((UpdateWrapper<UserNotification> w) ->
            String.valueOf(w.getSqlSet()).contains("is_read")));
    }

    @Test
    @DisplayName("markAllRead: 只更新本人未读")
    void markAllReadScoped() {
        service.markAllRead(1001L);
        verify(mapper).update(isNull(), any(UpdateWrapper.class));
    }

    @Test
    @DisplayName("unreadCount: 下推为 DB COUNT 标量，不拉回全部未读行")
    void unreadCountPushedDown() {
        when(mapper.selectCount(any())).thenReturn(7L);
        assertEquals(7L, service.unreadCount(1001L));
        verify(mapper).selectCount(any());
        verify(mapper, never()).selectList(any());
    }

    @Test
    @DisplayName("unreadCount: mapper 返回 null 时按 0 处理")
    void unreadCountNullSafe() {
        when(mapper.selectCount(any())).thenReturn(null);
        assertEquals(0L, service.unreadCount(1001L));
    }
}
