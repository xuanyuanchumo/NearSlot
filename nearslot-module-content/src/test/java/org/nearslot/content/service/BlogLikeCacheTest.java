package org.nearslot.content.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.common.api.CompletedOrderQuery;
import org.nearslot.content.mapper.BlogMapper;
import org.nearslot.content.mapper.UserFollowMapper;
import org.nearslot.content.mapper.UserSocialStatMapper;
import org.nearslot.framework.cache.CacheManager;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 点赞态多级缓存测试（BL-CONTENT-02 / FR-7）。
 *
 * 验收语义：isLiked 读穿 L1/L2（loader 只在未命中时回源 Set）；
 * like/unlike 成功路径必须失效缓存（否则缓存窗口内读到旧态）。
 */
class BlogLikeCacheTest {

    private BlogMapper blogMapper;
    private UserSocialStatMapper statMapper;
    private UserFollowMapper followMapper;
    private CompletedOrderQuery completedOrderQuery;
    private StringRedisTemplate redis;
    private SetOperations<String, String> setOps;
    private CacheManager cacheManager;
    private BlogService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        blogMapper = mock(BlogMapper.class);
        statMapper = mock(UserSocialStatMapper.class);
        followMapper = mock(UserFollowMapper.class);
        completedOrderQuery = mock(CompletedOrderQuery.class);
        redis = mock(StringRedisTemplate.class);
        setOps = mock(SetOperations.class);
        when(redis.opsForSet()).thenReturn(setOps);
        cacheManager = mock(CacheManager.class);
        service = new BlogService(blogMapper, statMapper, followMapper, completedOrderQuery, redis,
            new org.nearslot.content.config.ContentProperties(), cacheManager, new org.nearslot.content.service.NotifyService(
            mock(org.nearslot.content.mapper.UserNotificationMapper.class)),
            new org.nearslot.framework.security.SensitiveWordFilter());
    }

    private org.nearslot.content.entity.Blog blog() {
        var b = new org.nearslot.content.entity.Blog();
        b.setId(5001L);
        b.setUserId(2001L);
        b.setStatus(1);
        when(blogMapper.selectById(5001L)).thenReturn(b);
        return b;
    }

    @Test
    @DisplayName("isLiked 读穿缓存：经 CacheManager.get，loader 回源 Set")
    void isLikedGoesThroughCache() {
        when(cacheManager.get(anyString(), eq(Boolean.class), any(), anyLong()))
            .thenAnswer(inv -> ((java.util.function.Function<String, Boolean>) inv.getArgument(2))
                .apply(inv.getArgument(0)));
        when(setOps.isMember(anyString(), anyString())).thenReturn(true);

        assertTrue(service.isLiked(1001L, 5001L));
        // 读穿路径确实带了 (userId,blogId) 维度的 key
        verify(cacheManager).get(contains("1001:5001"), eq(Boolean.class), any(), anyLong());
        // loader 回源用的是点赞关系 Set（LIKE_KEY 前缀）
        verify(setOps).isMember(contains("blog:like:5001"), eq("1001"));
    }

    @Test
    @DisplayName("缓存命中时不再回源 Set（读放大消除的直接证据）")
    void cacheHitSkipsRedisSet() {
        when(cacheManager.get(anyString(), eq(Boolean.class), any(), anyLong()))
            .thenReturn(false);

        assertFalse(service.isLiked(1001L, 5001L));
        verify(setOps, never()).isMember(anyString(), anyString());
    }

    @Test
    @DisplayName("like 成功 -> 失效点赞态缓存键")
    void likeInvalidatesCache() {
        blog();
        when(setOps.add(anyString(), anyString())).thenReturn(1L);
        when(blogMapper.update(any(), any())).thenReturn(1);
        when(statMapper.update(any(), any())).thenReturn(1);

        service.like(1001L, 5001L);
        verify(cacheManager).invalidate(contains("1001:5001"));
    }

    @Test
    @DisplayName("unlike 成功 -> 失效点赞态缓存键")
    void unlikeInvalidatesCache() {
        blog();
        when(setOps.remove(anyString(), anyString())).thenReturn(1L);
        when(blogMapper.update(any(), any())).thenReturn(1);
        when(statMapper.update(any(), any())).thenReturn(1);

        service.unlike(1001L, 5001L);
        verify(cacheManager).invalidate(contains("1001:5001"));
    }
}
