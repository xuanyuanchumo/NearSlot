package org.nearslot.content.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.content.entity.Blog;
import org.nearslot.content.mapper.BlogMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Feed 单测（FR-8 / ADR-027）。
 *
 * 锁住本项目对参考项目最关键的改进：**大V 不写扩散**。
 * hmdp-plus 对每个粉丝逐个 ZADD，十万粉丝=十万次写；
 * 这里小V 走收件箱、大V 读取时合并，且合并数量有上限。
 */
class FeedServiceTest {

    private StringRedisTemplate redis;
    private ZSetOperations<String, String> zsetOps;
    private BlogMapper blogMapper;
    private FollowService followService;
    private BlogService blogService;
    private FeedService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        zsetOps = mock(ZSetOperations.class);
        when(redis.opsForZSet()).thenReturn(zsetOps);
        blogMapper = mock(BlogMapper.class);
        followService = mock(FollowService.class);
        blogService = mock(BlogService.class);
        service = new FeedService(redis, blogMapper, followService, blogService,
            new org.nearslot.content.config.ContentProperties());
    }

    @Test
    @DisplayName("timeline: 无关注无收件箱 -> 空页")
    void timelineEmpty() {
        when(zsetOps.reverseRange(anyString(), anyLong(), anyLong())).thenReturn(Set.of());
        when(followService.following(1001L)).thenReturn(List.of());

        var res = service.timeline(1001L, 1, 10);

        assertEquals(0, res.items().size());
    }

    @Test
    @DisplayName("timeline: 收件箱有内容 -> 返回笔记列表（倒序）")
    void timelineFromInbox() {
        when(zsetOps.reverseRange(anyString(), anyLong(), anyLong()))
            .thenReturn(new LinkedHashSet<>(List.of("7002", "7001")));
        when(followService.following(1001L)).thenReturn(List.of());
        Blog b1 = blog(7001L);
        Blog b2 = blog(7002L);
        when(blogMapper.selectByIds(anyCollection())).thenReturn(List.of(b1, b2));

        var res = service.timeline(1001L, 1, 10);

        assertEquals(2, res.items().size());
        // 新笔记（id 大）在前
        assertEquals("7002", res.items().get(0).get("id"));
    }

    @Test
    @DisplayName("timeline: 关注大V -> 读取时合并其最新笔记（不写扩散）")
    void timelineMergesBigV() {
        when(zsetOps.reverseRange(anyString(), anyLong(), anyLong())).thenReturn(Set.of());
        when(followService.following(1001L)).thenReturn(List.of(2002L));
        // 2002 粉丝数超阈值 -> 大V
        when(blogService.followerCounts(List.of(2002L))).thenReturn(Map.of(2002L, 50000));
        when(blogMapper.selectList(any())).thenReturn(List.of(bigVBlog(8001L, 2002L)));
        when(blogMapper.selectByIds(anyCollection())).thenReturn(List.of(blog(8001L)));

        var res = service.timeline(1001L, 1, 10);

        assertEquals(1, res.items().size());
        // BL-PERF-01：大V 内容仍是读时合并，但一次 IN 查询取代逐作者 selectList
        verify(blogMapper, times(1)).selectList(any());
        verify(blogService).followerCounts(List.of(2002L));
    }

    @Test
    @DisplayName("timeline: 关注小V -> 不读取时合并（内容在收件箱里）")
    void timelineSkipsSmallV() {
        when(zsetOps.reverseRange(anyString(), anyLong(), anyLong())).thenReturn(Set.of());
        when(followService.following(1001L)).thenReturn(List.of(3003L));
        when(blogService.followerCounts(List.of(3003L))).thenReturn(Map.of(3003L, 10));   // 小V

        service.timeline(1001L, 1, 10);

        // 小V 不触发实时合并查询
        verify(blogMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("timeline: 多个大V 合并只查一次库（BL-PERF-01 消除 N+1）")
    void timelineMergesManyBigVInOneQuery() {
        when(zsetOps.reverseRange(anyString(), anyLong(), anyLong())).thenReturn(Set.of());
        when(followService.following(1001L)).thenReturn(List.of(2002L, 2003L, 2004L));
        when(blogService.followerCounts(List.of(2002L, 2003L, 2004L)))
            .thenReturn(Map.of(2002L, 50000, 2003L, 20000, 2004L, 5));
        // 每个大V 2 篇候选；feedBlogsPerAuthor 默认 5，应全部保留
        when(blogMapper.selectList(any())).thenReturn(List.of(
            bigVBlog(8005L, 2002L), bigVBlog(8004L, 2002L),
            bigVBlog(8003L, 2003L), bigVBlog(8002L, 2003L)));
        when(blogMapper.selectByIds(anyCollection())).thenReturn(List.of(
            bigVBlog(8005L, 2002L), bigVBlog(8004L, 2002L),
            bigVBlog(8003L, 2003L), bigVBlog(8002L, 2003L)));

        var res = service.timeline(1001L, 1, 10);

        assertEquals(4, res.items().size());
        verify(blogMapper, times(1)).selectList(any());
        verify(blogService, times(1)).followerCounts(List.of(2002L, 2003L, 2004L));
        verify(blogService, never()).followerCountOf(anyLong());
    }

    @Test
    @DisplayName("timeline: 每个大V 最多取 feedBlogsPerAuthor 篇，小V 不参与合并")
    void timelineCapsPerBigV() {
        var props = new org.nearslot.content.config.ContentProperties();
        props.setFeedBlogsPerAuthor(2);
        service = new FeedService(redis, blogMapper, followService, blogService, props);
        when(zsetOps.reverseRange(anyString(), anyLong(), anyLong())).thenReturn(Set.of());
        when(followService.following(1001L)).thenReturn(List.of(2002L, 3003L));
        when(blogService.followerCounts(List.of(2002L, 3003L))).thenReturn(Map.of(2002L, 50000, 3003L, 10));
        // 候选按 id 倒序，2002 有 3 篇，只应保留最新 2 篇（8003、8002）
        when(blogMapper.selectList(any())).thenReturn(List.of(
            bigVBlog(8003L, 2002L), bigVBlog(8002L, 2002L), bigVBlog(8001L, 2002L)));
        when(blogMapper.selectByIds(anyCollection())).thenReturn(List.of(
            bigVBlog(8003L, 2002L), bigVBlog(8002L, 2002L)));

        var res = service.timeline(1001L, 1, 10);

        assertEquals(2, res.items().size());
        assertEquals("8003", res.items().get(0).get("id"));
        assertEquals("8002", res.items().get(1).get("id"));
    }

    @Test
    @DisplayName("timeline: 大V 合并超过 maxBigVMerge 时只取前 N 个作者")
    void timelineRespectsMaxBigVMerge() {
        var props = new org.nearslot.content.config.ContentProperties();
        props.setMaxBigVMerge(1);
        service = new FeedService(redis, blogMapper, followService, blogService, props);
        when(zsetOps.reverseRange(anyString(), anyLong(), anyLong())).thenReturn(Set.of());
        when(followService.following(1001L)).thenReturn(List.of(2002L, 2003L));
        when(blogService.followerCounts(List.of(2002L, 2003L))).thenReturn(Map.of(2002L, 50000, 2003L, 50000));
        when(blogMapper.selectList(any())).thenReturn(List.of(bigVBlog(8002L, 2002L), bigVBlog(8001L, 2003L)));
        when(blogMapper.selectByIds(anyCollection())).thenReturn(List.of(bigVBlog(8002L, 2002L)));

        var res = service.timeline(1001L, 1, 10);

        assertEquals(1, res.items().size());
        assertEquals("8002", res.items().get(0).get("id"));
    }

    @Test
    @DisplayName("timeline: 只回表当前页 id，点赞态走批量 likedStates（不再逐条 isLiked）")
    void timelinePagesBeforeHydratingAndBatchesLikes() {
        when(zsetOps.reverseRange(anyString(), anyLong(), anyLong()))
            .thenReturn(new LinkedHashSet<>(List.of("7003", "7002", "7001")));
        when(followService.following(1001L)).thenReturn(List.of());
        when(blogMapper.selectByIds(List.of(7003L, 7002L))).thenReturn(List.of(blog(7003L), blog(7002L)));
        when(blogService.likedStates(eq(1001L), anyCollection())).thenReturn(Map.of(7003L, true, 7002L, false));

        var res = service.timeline(1001L, 1, 2);

        assertEquals(2, res.items().size());
        assertEquals(Boolean.TRUE, res.items().get(0).get("isLiked"));
        assertEquals(Boolean.FALSE, res.items().get(1).get("isLiked"));
        verify(blogMapper, times(1)).selectByIds(List.of(7003L, 7002L));
        verify(blogService, times(1)).likedStates(eq(1001L), anyCollection());
        verify(blogService, never()).isLiked(anyLong(), anyLong());
    }

    private Blog bigVBlog(long id, long authorId) {
        Blog b = blog(id);
        b.setUserId(authorId);
        return b;
    }

    private Blog blog(long id) {
        Blog b = new Blog();
        b.setId(id);
        b.setUserId(4004L);
        b.setTitle("标题");
        b.setContent("内容");
        b.setLiked(1);
        b.setComments(0);
        return b;
    }
}
