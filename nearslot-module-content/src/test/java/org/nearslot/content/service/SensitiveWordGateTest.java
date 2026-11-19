package org.nearslot.content.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.common.api.CompletedOrderQuery;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.content.mapper.BlogCommentMapper;
import org.nearslot.content.mapper.BlogMapper;
import org.nearslot.content.mapper.UserFollowMapper;
import org.nearslot.content.mapper.UserNotificationMapper;
import org.nearslot.content.mapper.UserSocialStatMapper;
import org.nearslot.framework.cache.CacheManager;
import org.nearslot.framework.security.SensitiveWordFilter;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 敏感词发布闸测试（BL-CONTENT-03）：笔记/评论命中词库 → 40001 拒绝。
 * 用真实 SensitiveWordFilter（classpath 词库）+ mock mapper。
 */
class SensitiveWordGateTest {

    private BlogMapper blogMapper;
    private UserSocialStatMapper statMapper;
    private UserFollowMapper followMapper;
    private CompletedOrderQuery completedOrderQuery;
    private StringRedisTemplate redis;
    private CacheManager cacheManager;
    private BlogService blogService;
    private CommentService commentService;
    private org.nearslot.content.entity.Blog blog;

    /** 生产等价：显式加载 classpath 词库的 filter（@PostConstruct 在纯单测不执行）。 */
    private SensitiveWordFilter loadedFilter() throws Exception {
        SensitiveWordFilter filter = new SensitiveWordFilter();
        java.lang.reflect.Field path = SensitiveWordFilter.class.getDeclaredField("wordsPath");
        path.setAccessible(true);
        path.set(filter, "sensitive-words.txt");
        java.lang.reflect.Method init = SensitiveWordFilter.class.getDeclaredMethod("loadWords");
        init.setAccessible(true);
        init.invoke(filter);
        return filter;
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        blogMapper = mock(BlogMapper.class);
        statMapper = mock(UserSocialStatMapper.class);
        followMapper = mock(UserFollowMapper.class);
        completedOrderQuery = mock(CompletedOrderQuery.class);
        redis = mock(StringRedisTemplate.class);
        when(redis.opsForSet()).thenReturn(mock(SetOperations.class));
        cacheManager = mock(CacheManager.class);
        SensitiveWordFilter filter = loadedFilter();
        blogService = new BlogService(blogMapper, statMapper, followMapper, completedOrderQuery,
            redis, new org.nearslot.content.config.ContentProperties(), cacheManager,
            new org.nearslot.content.service.NotifyService(mock(UserNotificationMapper.class)),
            filter);
        commentService = new org.nearslot.content.service.CommentService(
            mock(org.nearslot.content.mapper.BlogCommentMapper.class), blogMapper,
            new org.nearslot.content.service.NotifyService(mock(UserNotificationMapper.class)),
            filter);

        blog = new org.nearslot.content.entity.Blog();
        blog.setId(5001L);
        blog.setUserId(1002L);
        blog.setStatus(1);
        when(blogMapper.selectById(5001L)).thenReturn(blog);
    }

    @Test
    @DisplayName("publish: 命中敏感词 → 40001（记录留痕但内容不落库）")
    void publishRejectsSensitive() {
        when(completedOrderQuery.isCompletedBy(1001L, 9001L)).thenReturn(true);
        BaseException ex = assertThrows(BaseException.class,
            () -> blogService.publish(1001L, 9001L, "标题", "这里有赌博内容", ""));
        assertEquals(BaseCode.BAD_REQUEST, ex.getCode());
        verify(blogMapper, never()).insert(any(org.nearslot.content.entity.Blog.class));
    }

    @Test
    @DisplayName("comment: 命中敏感词 → 40001")
    void commentRejectsSensitive() {
        BaseException ex = assertThrows(BaseException.class,
            () -> commentService.add(1001L, 5001L, null, "涉及毒品的话术"));
        assertEquals(BaseCode.BAD_REQUEST, ex.getCode());
    }

    @Test
    @DisplayName("正常文本放行（正向用例，防闸门误伤）")
    void cleanContentPasses() {
        when(completedOrderQuery.isCompletedBy(1001L, 9001L)).thenReturn(true);
        when(completedOrderQuery.shopIdOf(9001L)).thenReturn(1L);
        when(blogMapper.insert(any(org.nearslot.content.entity.Blog.class))).thenReturn(1);
        assertDoesNotThrow(() -> blogService.publish(1001L, 9001L, "标题", "正常的体验分享", ""));
    }
}
