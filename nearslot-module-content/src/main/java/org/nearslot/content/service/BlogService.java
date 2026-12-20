package org.nearslot.content.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.common.api.CompletedOrderQuery;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.common.page.PageResult;
import org.nearslot.content.entity.Blog;
import org.nearslot.content.entity.UserSocialStat;
import org.nearslot.content.mapper.BlogMapper;
import org.nearslot.content.mapper.UserSocialStatMapper;
import org.nearslot.framework.cache.RedisConstants;
import org.nearslot.framework.id.IdGenerator;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 探店笔记（FR-7）。
 *
 * **本项目化适配（ADR-026 / ADR-028）**：
 * 1. **履约驱动**：发布必须绑定一个**已完成**订单（经 common 契约
 *    {@link CompletedOrderQuery} 校验，不直接依赖 appointment 模块）。
 *    参考项目允许无订单发帖，内容与消费脱钩，无法防刷。
 * 2. **计数与关系分离**：liked/comments 走冗余列原子增减；
 *    "我是否点过赞"用 Redis Set，配合 CacheManager 可本地化，避免热点 key 读放大。
 * 3. **一单一笔记**：uk_blog_order 兜底，同一履约只能产出一篇（防刷内容）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BlogService {

    /** 点击数点赞关系集 key 前缀。 */
    private static final String LIKE_KEY = RedisConstants.PREFIX + "blog:like:";
    private final BlogMapper blogMapper;
    private final UserSocialStatMapper statMapper;
    private final org.nearslot.content.mapper.UserFollowMapper followMapper;
    private final CompletedOrderQuery completedOrderQuery;
    private final StringRedisTemplate redis;
    /** 内容域策略（大 V 阈值、缓存 TTL 等）外置到 `nearslot.content.*`。 */
    private final org.nearslot.content.config.ContentProperties props;
    /** 多级缓存（BL-CONTENT-02）：点赞态 L1(Caffeine)+L2(Redis)，消除热点 key 读放大。 */
    private final org.nearslot.framework.cache.CacheManager cacheManager;
    /** 站内通知（BL-OPS-02）：点赞通知作者。 */
    private final NotifyService notifyService;
    /** 敏感词过滤（BL-CONTENT-03）：DFA 词库在 framework，命中即拒。 */
    private final org.nearslot.framework.security.SensitiveWordFilter sensitiveWordFilter;

    /**
     * 发布笔记（履约驱动）。
     *
     * @param orderId 已完成订单号（ADR-026 硬性要求）
     */
    @Transactional(rollbackFor = Exception.class)
    public Long publish(Long userId, Long orderId, String title, String content, String images) {
        if (content == null || content.isBlank()) {
            throw new BaseException(BaseCode.BAD_REQUEST, "笔记内容不能为空");
        }
        // BL-CONTENT-03：敏感词校验（命中即拒 + 命中词留痕日志；不做静默截断）
        var hits = sensitiveWordFilter.findHits(title + "\n" + content);
        if (!hits.isEmpty()) {
            log.warn("笔记发布命中敏感词 userId={} orderId={} hits={}", userId, orderId, hits);
            throw new BaseException(BaseCode.BAD_REQUEST,
                "内容包含违规词汇，请修改后重试");
        }
        // ADR-026：只有本人已完成订单才能发笔记
        if (!completedOrderQuery.isCompletedBy(userId, orderId)) {
            throw new BaseException(BaseCode.FORBIDDEN,
                "仅本人已完成的预约可以发布笔记（履约驱动，防无消费刷内容）");
        }

        Blog blog = new Blog();
        blog.setId(IdGenerator.nextId());
        blog.setUserId(userId);
        blog.setOrderId(orderId);
        blog.setShopId(completedOrderQuery.shopIdOf(orderId));
        blog.setTitle(title == null ? "" : title);
        blog.setContent(content);
        blog.setImages(images == null ? "" : images);
        blog.setLiked(0);
        blog.setComments(0);
        blog.setStatus(1);
        try {
            blogMapper.insert(blog);
        } catch (DuplicateKeyException e) {
            // 一单一笔记：重复发布转成业务错误而非 500
            throw new BaseException(BaseCode.BAD_REQUEST, "该订单已发布过笔记");
        }

        // 作者笔记数 +1（冗余计数，不 COUNT）
        ensureStat(userId);
        statMapper.update(null,
            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<UserSocialStat>()
                .eq("user_id", userId)
                .setSql("blog_count = blog_count + 1"));

        pushFeedToFollowers(userId, blog.getId());
        log.info("笔记已发布 blogId={} userId={} orderId={}", blog.getId(), userId, orderId);
        return blog.getId();
    }

    /**
     * Feed 推送（ADR-027 拉模式）。
     *
     * **只推给小 V 收件箱**：作者粉丝数超过阈值时不写扩散，
     * 改由读取端合并。hmdp-plus 对每个粉丝逐个 ZADD，
     * 十万粉丝就是十万次写 —— 这是它最严重的性能缺陷。
     */
    private void pushFeedToFollowers(Long authorId, Long blogId) {
        int followerCount = followerCountOf(authorId);
        int bigVThreshold = props.getBigVThreshold();
        if (followerCount > bigVThreshold) {
            log.info("作者为大V(followers={})，跳过写扩散，读取端合并 authorId={}", followerCount, authorId);
            return;
        }
        // 只取前 N 个粉丝推送，避免单篇笔记无限放大（超过阈值的部分由读取端兜底）
        List<String> followers = followersOf(authorId, bigVThreshold);
        if (followers.isEmpty()) return;
        long now = System.currentTimeMillis();
        // BL-PERF-01：原实现对每个粉丝「ZADD + EXPIRE」两次往返（1000 粉 = 2000 次网络往返）。
        // 改为一次 pipeline 提交；每个收件箱仍显式续期 7d，语义与逐条一致。
        List<String> inboxKeys = new ArrayList<>(followers.size());
        for (String followerId : followers) {
            inboxKeys.add(RedisConstants.PREFIX + "feed:" + followerId);
        }
        byte[] blogIdBytes = String.valueOf(blogId).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        redis.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
            for (String inboxKey : inboxKeys) {
                byte[] key = inboxKey.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                connection.zSetCommands().zAdd(key, now, blogIdBytes);
                connection.keyCommands().expire(key, TimeUnit.DAYS.toSeconds(7));
            }
            return null;
        });
        log.info("Feed 已推送 blogId={} 收件人数={}（大V阈值 {}）", blogId, followers.size(), bigVThreshold);
    }

    /** 点赞（幂等：重复点赞不重复计数）。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean like(Long userId, Long blogId) {
        Blog blog = blogMapper.selectById(blogId);
        // 审计修复：已下架（status=2）的笔记此前仍可点赞/取消点赞并累加计数；
        // 与 detail/comment 的「仅 status=1 可交互」保持一致，下架内容只读不可互动。
        if (blog == null || blog.getStatus() == null || blog.getStatus() != 1) {
            throw new BaseException(BaseCode.NOT_FOUND, "笔记不存在");
        }
        // 用 Set 判重而不是查 DB：点赞是高并发读+写混合场景
        Long added = redis.opsForSet().add(LIKE_KEY + blogId, String.valueOf(userId));
        if (added == null || added == 0) {
            return false;   // 已点过，幂等返回
        }
        blogMapper.update(null,
            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<Blog>()
                .eq("id", blogId)
                .setSql("liked = liked + 1"));
        // 作者获赞数 +1
        statMapper.update(null,
            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<UserSocialStat>()
                .eq("user_id", blog.getUserId())
                .setSql("liked_received = liked_received + 1"));
        // BL-CONTENT-02：点赞态变化必须失效 L1+L2，否则缓存窗口内读到旧态
        cacheManager.invalidate(likeCacheKey(userId, blogId));
        // BL-OPS-02：通知作者（自己给自己点赞不通知）；旁路 fail-open
        if (!userId.equals(blog.getUserId())) {
            notifyService.notify(blog.getUserId(), "like", "收到新的点赞",
                "你的笔记《" + (blog.getTitle() == null ? "" : blog.getTitle()) + "》收到新的点赞", blogId);
        }
        return true;
    }

    /** 取消点赞。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean unlike(Long userId, Long blogId) {
        Blog blog = blogMapper.selectById(blogId);
        if (blog == null || blog.getStatus() == null || blog.getStatus() != 1) {
            throw new BaseException(BaseCode.NOT_FOUND, "笔记不存在");
        }
        Long removed = redis.opsForSet().remove(LIKE_KEY + blogId, String.valueOf(userId));
        if (removed == null || removed == 0) return false;
        // BL-CONTENT-02：取消点赞同样失效点赞态缓存
        cacheManager.invalidate(likeCacheKey(userId, blogId));
        // 用 GREATEST 防负数（并发取消可能重复减）
        blogMapper.update(null,
            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<Blog>()
                .eq("id", blogId)
                .setSql("liked = GREATEST(liked - 1, 0)"));
        statMapper.update(null,
            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<UserSocialStat>()
                .eq("user_id", blog.getUserId())
                .setSql("liked_received = GREATEST(liked_received - 1, 0)"));
        return true;
    }

    /** 点赞态缓存 key（BL-CONTENT-02）：L1/L2 均走该 key，点赞/取消时失效。 */
    private String likeCacheKey(Long userId, Long blogId) {
        return RedisConstants.PREFIX + "blog:like:cached:" + userId + ":" + blogId;
    }

    /**
     * 是否已点赞（BL-CONTENT-02）：经多级缓存读——
     * L1 Caffeine 命中零网络；L2 Redis 命中免 SISMEMBER；loader 才回源 Set。
     * TTL 取 `nearslot.content.relation-cache-hours`（CacheManager 内部再叠雪崩抖动）。
     * 热点笔记列表页此前每行一次 SISMEMBER，20 条 = 20 次 Redis 往返，读放大由此消除。
     */
    public boolean isLiked(Long userId, Long blogId) {
        if (userId == null) return false;
        Boolean cached = cacheManager.get(likeCacheKey(userId, blogId), Boolean.class,
            k -> {
                boolean v = Boolean.TRUE.equals(
                    redis.opsForSet().isMember(LIKE_KEY + blogId, String.valueOf(userId)));
                return v;
            },
            props.getRelationCacheHours() * 3600L);
        return Boolean.TRUE.equals(cached);
    }

    /**
     * 批量查点赞态（BL-PERF-01）：列表页原实现逐行调用 {@link #isLiked}，
     * 每行一次 L1/L2 读穿（L2 未命中时还要一次 SET 成员判断）。
     * 现改为 {@link CacheManager#getAll} 一次 multiGet + 缺失键一次批量回源（pipeline SISMEMBER）。
     *
     * @return blogId → 是否已点赞（仅包含入参中存在的键；userId 为空返回空 Map）
     */
    public Map<Long, Boolean> likedStates(Long userId, Collection<Long> blogIds) {
        if (userId == null || blogIds == null || blogIds.isEmpty()) return Map.of();
        List<Long> ids = blogIds.stream().distinct().toList();
        List<String> cacheKeys = ids.stream().map(id -> likeCacheKey(userId, id)).toList();
        Map<String, Boolean> states = cacheManager.getAll(cacheKeys, Boolean.class,
            missing -> loadLikeStatesFromSet(userId, missing), props.getRelationCacheHours() * 3600L);
        if (states == null) states = Map.of();
        Map<Long, Boolean> out = new LinkedHashMap<>();
        for (int i = 0; i < ids.size(); i++) {
            out.put(ids.get(i), Boolean.TRUE.equals(states.get(cacheKeys.get(i))));
        }
        return out;
    }

    /** 批量回源：一次 pipeline 对多个 blog:like:{id} 执行 SISMEMBER，避免逐条往返。 */
    private Map<String, Boolean> loadLikeStatesFromSet(Long userId, Collection<String> cacheKeys) {
        List<String> keys = new ArrayList<>(cacheKeys);
        if (keys.isEmpty()) return Map.of();
        String member = String.valueOf(userId);
        List<Object> results = redis.executePipelined(
            (org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
                for (String cacheKey : keys) {
                    // cacheKey 形如 nearslot:blog:like:cached:{uid}:{blogId}
                    String blogId = cacheKey.substring(cacheKey.lastIndexOf(':') + 1);
                    connection.setCommands().sIsMember(
                        (LIKE_KEY + blogId).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        member.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                return null;
            });
        Map<String, Boolean> out = new HashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            Object v = results == null || i >= results.size() ? null : results.get(i);
            out.put(keys.get(i), Boolean.TRUE.equals(v));
        }
        return out;
    }

    /** 笔记详情（含点赞态）。 */
    public Map<String, Object> detail(Long userId, Long blogId) {
        Blog blog = blogMapper.selectById(blogId);
        if (blog == null || blog.getStatus() == null || blog.getStatus() != 1) {
            throw new BaseException(BaseCode.NOT_FOUND, "笔记不存在");
        }
        return toView(blog, isLiked(userId, blogId));
    }

    /** 热门笔记（按冗余列 liked 排序，禁止 COUNT/聚合）。 */
    public PageResult<Map<String, Object>> hot(Long userId, long page, long size) {
        var q = com.baomidou.mybatisplus.core.toolkit.Wrappers.<Blog>lambdaQuery()
            .eq(Blog::getStatus, 1)
            .orderByDesc(Blog::getLiked)
            .orderByDesc(Blog::getId);
        var p = blogMapper.selectPage(
            new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(page, size), q);
        return toPage(p, userId);
    }

    /** 我的笔记。 */
    public PageResult<Map<String, Object>> mine(Long userId, long page, long size) {
        // BL-AUTH-02：私有列表必须有登录态（拦截器已拦 401，这里再做服务层兜底，
        // 防止未来有人绕过拦截器直接调用时把 null 当条件查出空页/误数据）。
        if (userId == null) {
            throw new BaseException(BaseCode.UNAUTHORIZED, "请先登录");
        }
        var q = com.baomidou.mybatisplus.core.toolkit.Wrappers.<Blog>lambdaQuery()
            .eq(Blog::getUserId, userId)
            .orderByDesc(Blog::getId);
        var p = blogMapper.selectPage(
            new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(page, size), q);
        return toPage(p, userId);
    }

    /** 按店铺查笔记（店铺详情页"用户评价"入口）。 */
    public PageResult<Map<String, Object>> byShop(Long userId, Long shopId, long page, long size) {
        var q = com.baomidou.mybatisplus.core.toolkit.Wrappers.<Blog>lambdaQuery()
            .eq(Blog::getShopId, shopId)
            .eq(Blog::getStatus, 1)
            .orderByDesc(Blog::getId);
        var p = blogMapper.selectPage(
            new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(page, size), q);
        return toPage(p, userId);
    }

    /** 列表分页统一装配（BL-PERF-01）：点赞态一次批量取，禁止逐行 isLiked。 */
    private PageResult<Map<String, Object>> toPage(
            com.baomidou.mybatisplus.extension.plugins.pagination.Page<Blog> p, Long userId) {
        List<Blog> records = p.getRecords();
        Map<Long, Boolean> states = likedStates(userId, records.stream().map(Blog::getId).toList());
        List<Map<String, Object>> items = records.stream()
            .map(b -> toView(b, Boolean.TRUE.equals(states.get(b.getId())))).toList();
        return PageResult.ofPage(items, p.getTotal(), p.getCurrent(), p.getSize(), p.getPages());
    }

    private Map<String, Object> toView(Blog b, boolean liked) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("id", String.valueOf(b.getId()));
        m.put("userId", String.valueOf(b.getUserId()));
        m.put("shopId", b.getShopId() == null ? null : String.valueOf(b.getShopId()));
        m.put("title", b.getTitle());
        m.put("content", b.getContent());
        m.put("images", b.getImages() == null || b.getImages().isBlank()
            ? List.of() : List.of(b.getImages().split(",")));
        m.put("liked", b.getLiked());
        m.put("comments", b.getComments());
        m.put("isLiked", liked);
        m.put("createdAt", b.getCreatedAt());
        return m;
    }

    /** 粉丝数（读冗余计数表，不 COUNT）。 */
    public int followerCountOf(Long userId) {
        UserSocialStat stat = statMapper.selectById(userId);
        return stat == null || stat.getFollowerCount() == null ? 0 : stat.getFollowerCount();
    }

    /**
     * 批量取粉丝数（BL-PERF-01）：Feed 合并大 V 时一次 {@code IN} 查询，
     * 替代对关注列表逐个 {@code selectById}（N+1 DB 往返）。
     * 缺失统计行的用户按 0 粉丝处理（与 {@link #followerCountOf} 一致）。
     */
    public Map<Long, Integer> followerCounts(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) return Map.of();
        List<Long> ids = userIds.stream().distinct().toList();
        List<UserSocialStat> stats = statMapper.selectBatchIds(ids);
        Map<Long, Integer> counts = new HashMap<>();
        for (Long id : ids) counts.put(id, 0);
        if (stats != null) {
            for (UserSocialStat s : stats) {
                if (s != null && s.getUserId() != null) {
                    counts.put(s.getUserId(), s.getFollowerCount() == null ? 0 : s.getFollowerCount());
                }
            }
        }
        return counts;
    }

    /**
     * 取粉丝 ID 列表。
     *
     * 优先读 Redis Set（FollowService 关注时维护），为空则回源关系表并重建缓存 ——
     * 缓存丢失不能让推送静默失败（参考项目的写扩散若 Redis 挂了就丢 Feed）。
     */
    private List<String> followersOf(Long authorId, int limit) {
        String key = RedisConstants.PREFIX + "followers:" + authorId;
        var cached = redis.opsForSet().members(key);
        if (cached != null && !cached.isEmpty()) {
            return cached.stream().limit(limit).toList();
        }
        var rows = followMapper.selectList(
            com.baomidou.mybatisplus.core.toolkit.Wrappers.<org.nearslot.content.entity.UserFollow>lambdaQuery()
                .eq(org.nearslot.content.entity.UserFollow::getFollowUserId, authorId)
                .last("LIMIT " + limit));
        if (rows.isEmpty()) return List.of();
        String[] ids = rows.stream()
            .map(r -> String.valueOf(r.getUserId())).toArray(String[]::new);
        redis.opsForSet().add(key, ids);
        redis.expire(key, props.getRelationCacheHours(), TimeUnit.HOURS);
        return List.of(ids);
    }

    /** 确保统计行存在（存在则不动，避免重复 insert 撞主键）。 */
    private void ensureStat(Long userId) {
        if (statMapper.selectById(userId) != null) return;
        UserSocialStat stat = new UserSocialStat();
        stat.setUserId(userId);
        stat.setFollowingCount(0);
        stat.setFollowerCount(0);
        stat.setBlogCount(0);
        stat.setLikedReceived(0);
        try {
            statMapper.insert(stat);
        } catch (DuplicateKeyException ignored) {
            // 并发首次写入：已存在即可
        }
    }
}
