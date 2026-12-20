package org.nearslot.content.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.nearslot.common.api.CompletedOrderQuery;
import org.nearslot.content.entity.Blog;
import org.nearslot.content.entity.UserSocialStat;
import org.nearslot.content.mapper.BlogMapper;
import org.nearslot.content.mapper.UserFollowMapper;
import org.nearslot.content.mapper.UserNotificationMapper;
import org.nearslot.content.mapper.UserSocialStatMapper;
import org.nearslot.framework.cache.CacheManager;
import org.nearslot.framework.cache.RedisConstants;
import org.nearslot.framework.security.SensitiveWordFilter;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 内容社区批量读/写回归（BL-PERF-01）。
 *
 * <p>锁住三件事：
 * 1. 列表页点赞态一次批量读穿（{@link CacheManager#getAll}），不再逐行 {@code isLiked}；
 * 2. 批量回源用一次 Redis pipeline（SISMEMBER × N），不是 N 次网络往返；
 * 3. 发帖写扩散用一次 pipeline（ZADD+EXPIRE × N），粉丝数批量查询只发一次 IN。
 */
class BlogBatchReadTest {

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
            new org.nearslot.content.config.ContentProperties(), cacheManager,
            new NotifyService(mock(UserNotificationMapper.class)), new SensitiveWordFilter());
    }

    private Blog blog(long id, long liked) {
        Blog b = new Blog();
        b.setId(id);
        b.setUserId(2002L);
        b.setTitle("标题");
        b.setContent("内容");
        b.setLiked((int) liked);
        b.setComments(0);
        b.setStatus(1);
        return b;
    }

    @Test
    @DisplayName("likedStates: 一次 getAll 带全部 (userId, blogId) 维度 key，loader 一次 pipeline 回源")
    @SuppressWarnings("unchecked")
    void likedStatesBatchesCacheAndPipeline() {
        when(cacheManager.getAll(anyCollection(), eq(Boolean.class), any(), anyLong())).thenAnswer(inv -> {
            Collection<String> keys = inv.getArgument(0);
            java.util.function.Function<Collection<String>, Map<String, Boolean>> loader = inv.getArgument(2);
            // pipeline 对每个 key 执行一次 SISMEMBER：5001=true, 5002=false
            when(redis.executePipelined(any(RedisCallback.class)))
                .thenReturn(new ArrayList<>(List.of(Boolean.TRUE, Boolean.FALSE)));
            return loader.apply(keys);
        });

        Map<Long, Boolean> states = service.likedStates(1001L, List.of(5001L, 5002L));

        assertEquals(Boolean.TRUE, states.get(5001L));
        assertEquals(Boolean.FALSE, states.get(5002L));
        ArgumentCaptor<Collection<String>> keysCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(cacheManager).getAll(keysCaptor.capture(), eq(Boolean.class), any(), eq(3600L));
        List<String> keys = new ArrayList<>(keysCaptor.getValue());
        assertEquals(List.of(RedisConstants.PREFIX + "blog:like:cached:1001:5001",
            RedisConstants.PREFIX + "blog:like:cached:1001:5002"), keys);
        // 批量回源只发一次 pipeline，且不逐条 SISMEMBER / 不走单键 get
        verify(redis, times(1)).executePipelined(any(RedisCallback.class));
        verify(setOps, never()).isMember(anyString(), anyString());
        verify(cacheManager, never()).get(anyString(), eq(Boolean.class), any(), anyLong());
    }

    @Test
    @DisplayName("likedStates: userId 为空 / 列表为空 -> 空 Map，不访问缓存")
    void likedStatesShortCircuits() {
        assertTrue(service.likedStates(null, List.of(5001L)).isEmpty());
        assertTrue(service.likedStates(1001L, List.of()).isEmpty());
        verifyNoInteractions(cacheManager, redis);
    }

    @Test
    @DisplayName("hot/mine/byShop: 每页只调用一次批量点赞态，不再逐行 isLiked")
    @SuppressWarnings("unchecked")
    void listPagesUseBatchLikedStates() {
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Blog> p =
            new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 10);
        p.setRecords(List.of(blog(5001L, 3), blog(5002L, 1), blog(5003L, 0)));
        p.setTotal(3);
        when(blogMapper.selectPage(any(), any())).thenReturn(p);
        when(cacheManager.getAll(anyCollection(), eq(Boolean.class), any(), anyLong()))
            .thenReturn(Map.of(
                RedisConstants.PREFIX + "blog:like:cached:1001:5001", Boolean.TRUE,
                RedisConstants.PREFIX + "blog:like:cached:1001:5002", Boolean.FALSE,
                RedisConstants.PREFIX + "blog:like:cached:1001:5003", Boolean.TRUE));

        var hot = service.hot(1001L, 1, 10);
        var mine = service.mine(1001L, 1, 10);
        var byShop = service.byShop(1001L, 5001L, 1, 10);

        assertEquals(Boolean.TRUE, hot.items().get(0).get("isLiked"));
        assertEquals(Boolean.FALSE, mine.items().get(1).get("isLiked"));
        assertEquals(Boolean.TRUE, byShop.items().get(2).get("isLiked"));
        // 3 个列表页 × 每页 3 行 = 9 行，但只应发生 3 次 getAll（每页 1 次），0 次单键 get
        verify(cacheManager, times(3)).getAll(anyCollection(), eq(Boolean.class), any(), anyLong());
        verify(cacheManager, never()).get(anyString(), eq(Boolean.class), any(), anyLong());
    }

    @Test
    @DisplayName("followerCounts: 一次 selectBatchIds，缺失统计行按 0 处理")
    void followerCountsBatchesAndDefaultsZero() {
        UserSocialStat s1 = new UserSocialStat();
        s1.setUserId(2002L);
        s1.setFollowerCount(50000);
        when(statMapper.selectBatchIds(List.of(2002L, 2003L, 2004L))).thenReturn(List.of(s1));
        when(statMapper.selectById(anyLong())).thenThrow(new AssertionError("禁止 N+1 单条查询"));

        Map<Long, Integer> counts = service.followerCounts(List.of(2002L, 2003L, 2004L, 2002L));

        assertEquals(50000, counts.get(2002L));
        assertEquals(0, counts.get(2003L));
        assertEquals(0, counts.get(2004L));
        verify(statMapper, times(1)).selectBatchIds(anyCollection());
        verify(statMapper, never()).selectById(anyLong());
    }

    @Test
    @DisplayName("publish: 小V 多粉丝写扩散用一次 pipeline，不再逐粉丝 ZADD+EXPIRE 往返")
    void publishFeedPushUsesSinglePipeline() {
        when(completedOrderQuery.isCompletedBy(1001L, 9001L)).thenReturn(true);
        when(completedOrderQuery.shopIdOf(9001L)).thenReturn(5001L);
        when(statMapper.selectById(1001L)).thenReturn(new UserSocialStat());
        when(statMapper.selectById(2002L)).thenReturn(new UserSocialStat());
        UserSocialStat authorStat = new UserSocialStat();
        authorStat.setUserId(1001L);
        authorStat.setFollowerCount(3);
        when(statMapper.selectById(1001L)).thenReturn(authorStat);
        when(setOps.members(RedisConstants.PREFIX + "followers:1001"))
            .thenReturn(new LinkedHashSet<>(List.of("3001", "3002", "3003")));
        when(redis.executePipelined(any(RedisCallback.class))).thenReturn(List.of());

        service.publish(1001L, 9001L, "标题", "内容", "");

        verify(redis, times(1)).executePipelined(any(RedisCallback.class));
        // 不再逐粉丝调用 opsForZSet().add / expire（全走 pipeline 回调）
        verify(redis, never()).opsForZSet();
        verify(redis, never()).expire(anyString(), anyLong(), any(TimeUnit.class));
    }
}
