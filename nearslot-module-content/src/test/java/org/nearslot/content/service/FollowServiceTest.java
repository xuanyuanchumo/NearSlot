package org.nearslot.content.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.content.entity.UserFollow;
import org.nearslot.content.entity.UserSocialStat;
import org.nearslot.content.mapper.UserFollowMapper;
import org.nearslot.content.mapper.UserSocialStatMapper;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 关注关系单测（FR-8 / ADR-028）。
 *
 * 锁住"计数与关系分离"：计数走冗余列原子增减，**不得 COUNT**；
 * 关注/取关都必须双向维护计数与缓存。
 */
class FollowServiceTest {

    private UserFollowMapper followMapper;
    private UserSocialStatMapper statMapper;
    private StringRedisTemplate redis;
    private SetOperations<String, String> setOps;
    private FollowService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        followMapper = mock(UserFollowMapper.class);
        statMapper = mock(UserSocialStatMapper.class);
        redis = mock(StringRedisTemplate.class);
        setOps = mock(SetOperations.class);
        when(redis.opsForSet()).thenReturn(setOps);
        service = new FollowService(followMapper, statMapper, redis,
            new org.nearslot.content.config.ContentProperties(), new org.nearslot.content.service.NotifyService(
            mock(org.nearslot.content.mapper.UserNotificationMapper.class)));
    }

    @Test
    @DisplayName("follow: 不能关注自己 -> 40001")
    void cannotFollowSelf() {
        BaseException ex = assertThrows(BaseException.class,
            () -> service.follow(1001L, 1001L, true));
        assertEquals(BaseCode.BAD_REQUEST, ex.getCode());
    }

    @Test
    @DisplayName("follow: 首次关注 -> 关系落库 + 双向计数 +1 + 双向缓存")
    void followFirstTime() {
        when(statMapper.selectById(anyLong())).thenReturn(new UserSocialStat());
        doReturn(1).when(followMapper).insert(any(UserFollow.class));

        assertTrue(service.follow(1001L, 2002L, true));

        verify(followMapper).insert(any(UserFollow.class));
        // 两个方向的计数更新（关注数 / 粉丝数）
        verify(statMapper, times(2)).update(isNull(), any());
        // 两个方向的缓存
        verify(setOps, times(2)).add(anyString(), anyString());
        // 关键：绝不能用 selectCount 统计（ADR-028）
        verify(followMapper, never()).selectCount(any());
    }

    @Test
    @DisplayName("follow: 重复关注 -> 返回 false（幂等），不重复加计数")
    void followIdempotent() {
        when(followMapper.insert(any(UserFollow.class)))
            .thenThrow(new org.springframework.dao.DuplicateKeyException("uk_follow"));

        assertFalse(service.follow(1001L, 2002L, true));

        verify(statMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("unfollow: 未关注 -> false，不改计数")
    void unfollowNotFollowing() {
        when(followMapper.delete(any())).thenReturn(0);

        assertFalse(service.follow(1001L, 2002L, false));

        verify(statMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("unfollow: 已关注 -> 删关系 + 双向计数 -1（GREATEST 防负）")
    void unfollowWorks() {
        when(followMapper.delete(any())).thenReturn(1);

        assertTrue(service.follow(1001L, 2002L, false));

        verify(followMapper).delete(any());
        verify(statMapper, times(2)).update(isNull(), any());
    }

    @Test
    @DisplayName("isFollowing: 缓存命中直接返回 true（不查 DB）")
    void isFollowingFromCache() {
        when(setOps.isMember(anyString(), anyString())).thenReturn(true);

        assertTrue(service.isFollowing(1001L, 2002L));

        verify(followMapper, never()).selectCount(any());
    }

    @Test
    @DisplayName("statOf: 读冗余计数，不 COUNT 关系表")
    void statReadsRedundantCounter() {
        UserSocialStat s = new UserSocialStat();
        s.setUserId(1001L);
        s.setFollowingCount(5);
        s.setFollowerCount(8);
        s.setBlogCount(3);
        s.setLikedReceived(20);
        when(statMapper.selectById(1001L)).thenReturn(s);

        var m = service.statOf(1001L);

        assertEquals(5, m.get("followingCount"));
        assertEquals(8, m.get("followerCount"));
        assertEquals(3, m.get("blogCount"));
        verify(followMapper, never()).selectCount(any());
    }

    @Test
    @DisplayName("statOf: 无记录 -> 全 0，不抛异常")
    void statMissing() {
        when(statMapper.selectById(1001L)).thenReturn(null);

        assertEquals(0, service.statOf(1001L).get("followerCount"));
    }

    @Test
    @DisplayName("审计修复：空参数 -> 40001（不静默写库）")
    void followNullArgsRejected() {
        assertEquals(BaseCode.BAD_REQUEST,
            assertThrows(BaseException.class, () -> service.follow(null, 2002L, true)).getCode());
        assertEquals(BaseCode.BAD_REQUEST,
            assertThrows(BaseException.class, () -> service.follow(1001L, null, true)).getCode());
        verifyNoInteractions(followMapper);
    }

    @Test
    @DisplayName("审计修复：首次关注时统计行不存在 -> 自动 ensureStat 初始化后再增减计数")
    void followCreatesMissingStats() {
        when(statMapper.selectById(anyLong())).thenReturn(null);
        when(followMapper.insert(any(UserFollow.class))).thenReturn(1);

        assertTrue(service.follow(1001L, 2002L, true));

        // 两个用户各初始化一行（1001 一次 + 2002 一次；selectById 首次为 null 才 insert）
        verify(statMapper, times(2)).insert(any(UserSocialStat.class));
        verify(statMapper, times(2)).update(isNull(), any());
    }

    @Test
    @DisplayName("isFollowing: 缓存未命中回源 DB，命中后回填缓存；未关注返回 false")
    void isFollowingFallsBackToDb() {
        when(setOps.isMember(anyString(), anyString())).thenReturn(false);
        when(followMapper.selectCount(any())).thenReturn(1L);
        assertTrue(service.isFollowing(1001L, 2002L));
        verify(setOps).add(anyString(), eq("2002"));

        when(followMapper.selectCount(any())).thenReturn(0L);
        assertFalse(service.isFollowing(1001L, 2003L));
    }

    @Test
    @DisplayName("isFollowing: 任一参数为 null -> false，不访问缓存/DB")
    void isFollowingNullSafe() {
        assertFalse(service.isFollowing(null, 2002L));
        assertFalse(service.isFollowing(1001L, null));
        verifyNoInteractions(redis, followMapper);
    }

    @Test
    @DisplayName("following/followers: 缓存命中直接解析；缓存为空回源关系表")
    void followingAndFollowersReadCacheOrDb() {
        when(setOps.members(anyString())).thenReturn(Set.of("2002", "2003"));
        assertEquals(2, service.following(1001L).size());
        assertEquals(2, service.followers(1001L).size());

        when(setOps.members(anyString())).thenReturn(Set.of());
        UserFollow f = new UserFollow();
        f.setUserId(1001L);
        f.setFollowUserId(2002L);
        when(followMapper.selectList(any())).thenReturn(java.util.List.of(f));
        // following 返回被关注者（followUserId），followers 返回关注者（userId）
        assertEquals(java.util.List.of(2002L), service.following(1001L));
        assertEquals(java.util.List.of(1001L), service.followers(2002L));
    }
}
