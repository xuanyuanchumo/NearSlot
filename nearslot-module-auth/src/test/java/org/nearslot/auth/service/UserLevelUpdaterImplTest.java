package org.nearslot.auth.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.auth.config.AuthProperties;
import org.nearslot.auth.entity.User;
import org.nearslot.auth.mapper.UserMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 会员等级单调升级（FR-1.4 / ADR-029）。 */
class UserLevelUpdaterImplTest {

    private final UserMapper userMapper = mock(UserMapper.class);
    private final AuthProperties props = new AuthProperties();
    private final UserLevelUpdaterImpl service = new UserLevelUpdaterImpl(userMapper, props);

    @Test
    @DisplayName("按累计消费阈值计算目标等级并条件更新（只升不降）")
    void upgradesMonotonically() {
        User u = new User();
        u.setLevel(3);
        when(userMapper.selectById(1001L)).thenReturn(u);

        assertEquals(3, service.upgradeBySpent(1001L, 35000L));
        verify(userMapper).update(isNull(), argThat(w -> w != null));
    }

    @Test
    @DisplayName("未达到任何阈值保持 Lv1")
    void staysAtLevelOne() {
        User u = new User();
        u.setLevel(1);
        when(userMapper.selectById(1001L)).thenReturn(u);
        assertEquals(1, service.upgradeBySpent(1001L, 100L));
        verify(userMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("超高消费封顶 Lv10，空用户与非法入参不抛异常")
    void capsAtTenAndHandlesNull() {
        User u = new User();
        u.setLevel(10);
        when(userMapper.selectById(1001L)).thenReturn(u);
        assertEquals(10, service.upgradeBySpent(1001L, 999999999L));
        assertEquals(0, service.upgradeBySpent(null, 100000L));
        assertEquals(0, service.upgradeBySpent(1001L, 0L));
    }
}
