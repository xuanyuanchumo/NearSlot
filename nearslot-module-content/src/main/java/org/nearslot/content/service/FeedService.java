package org.nearslot.content.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.common.page.PageResult;
import org.nearslot.content.entity.Blog;
import org.nearslot.content.mapper.BlogMapper;
import org.nearslot.framework.cache.RedisConstants;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Feed 流（FR-8 / ADR-027 拉模式）。
 *
 * **为什么不照抄 hmdp-plus 的写扩散**：
 * 它的 saveBlog 对每个粉丝逐个 ZADD，粉丝 10 万就是 10 万次 Redis 写。
 * NearSlot 采用混合模式：
 *   · 小 V（粉丝 ≤ 1000）：发帖时写进粉丝收件箱（读时零成本）；
 *   · 大 V：发帖不扩散，读 Feed 时实时合并其最新笔记。
 *
 * 这样既保留"关注了马上能看到"的体验，又把单次发帖的写放大限制在 1000 次以内。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FeedService {

    private final StringRedisTemplate redis;
    private final BlogMapper blogMapper;
    private final FollowService followService;
    private final BlogService blogService;
    /** 内容域策略（大 V 阈值、合并上限、作者取样数）外置到 `nearslot.content.*`。 */
    private final org.nearslot.content.config.ContentProperties props;

    /**
     * 读关注流。
     *
     * @param userId 当前用户
     * @param page   页码（拉模式按游标语义简化为"取前 N 条"，深分页走 hot）
     */
    public PageResult<Map<String, Object>> timeline(Long userId, long page, long size) {
        // 审计修复：page/size 未夹取时，page<=0 会算出负的 from/subList 抛 IndexOutOfBounds，
        // size<=0 会导致 fetch<=0 或除零。统一夹取后再计算窗口。
        long safePage = page < 1 ? 1 : page;
        long safeSize = size < 1 ? 10 : Math.min(size, 100);
        int fetch = (int) Math.min(safeSize * safePage, props.getFeedMaxFetch());

        // 1) 收件箱：小 V 发帖时已写入的 ZSet（按时间倒序）
        Set<String> inboxIds = redis.opsForZSet()
            .reverseRange(RedisConstants.PREFIX + "feed:" + userId, 0, fetch - 1);

        // 2) 大 V 的最新笔记：读取时合并（ADR-027）
        Set<Long> merged = new LinkedHashSet<>();
        if (inboxIds != null) {
            inboxIds.forEach(id -> merged.add(Long.valueOf(id)));
        }
        mergeBigVBlogs(userId, merged);

        if (merged.isEmpty()) {
            return PageResult.empty(safePage, safeSize);
        }
        // BL-PERF-01：候选 id 已在内存按时间倒序，只对「当前页」的 id 回表，
        // 不再把最多 feedMaxFetch(200) 条完整正文全部拉回内存再 subList。
        List<Long> orderedIds = merged.stream().sorted(java.util.Comparator.reverseOrder()).toList();
        int from = (int) Math.min((safePage - 1) * safeSize, orderedIds.size());
        int to = (int) Math.min(from + safeSize, orderedIds.size());
        List<Long> pageIds = orderedIds.subList(from, to);
        if (pageIds.isEmpty()) {
            return PageResult.ofPage(List.of(), orderedIds.size(), safePage, safeSize,
                (orderedIds.size() + safeSize - 1) / safeSize);
        }
        // 注意：MyBatis-Plus 的 selectByIds 可能返回**不可变列表**，
        // 直接 sort() 会抛 UnsupportedOperationException（单测已复现）。
        // 这里包一层可变副本，避免运行时炸在 Feed 首页这种高频路径上。
        List<Blog> blogs = new ArrayList<>(blogMapper.selectByIds(pageIds));
        // 按 id 倒序（新笔记在前）
        blogs.sort((a, b) -> Long.compare(b.getId(), a.getId()));
        // BL-PERF-01：当前页点赞态一次批量取（原实现逐条 isLiked → N 次缓存/Redis 往返）
        Map<Long, Boolean> likedStates = blogService.likedStates(userId,
            blogs.stream().map(Blog::getId).toList());
        List<Map<String, Object>> items = blogs.stream()
            .map(b -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", String.valueOf(b.getId()));
                m.put("userId", String.valueOf(b.getUserId()));
                m.put("title", b.getTitle());
                m.put("content", b.getContent());
                m.put("liked", b.getLiked());
                m.put("comments", b.getComments());
                m.put("isLiked", Boolean.TRUE.equals(likedStates.get(b.getId())));
                m.put("createdAt", b.getCreatedAt());
                return m;
            }).toList();
        return PageResult.ofPage(items, orderedIds.size(), safePage, safeSize,
            (orderedIds.size() + safeSize - 1) / safeSize);
    }

    /**
     * 读取时合并大 V 最新笔记（ADR-027，BL-PERF-01 批量化）。
     *
     * <p>原实现：对每个关注作者单独查一次粉丝数（N 次 DB），再对每个大 V 单独
     * {@code selectList}（M 次 DB）。现改为：一次 {@code selectBatchIds} 取全部粉丝数，
     * 再用一次 {@code IN (大V ids)} 查询把候选大 V 的最新笔记一并取回，在内存中按作者
     * 截取 {@code feedBlogsPerAuthor} 条，保持「每个大 V 最多取最新 K 篇」的语义。
     */
    private void mergeBigVBlogs(Long userId, Set<Long> merged) {
        List<Long> following = followService.following(userId);
        if (following == null || following.isEmpty()) return;
        Map<Long, Integer> counts = blogService.followerCounts(following);
        List<Long> bigVIds = new ArrayList<>();
        for (Long authorId : following) {
            if (counts.getOrDefault(authorId, 0) > props.getBigVThreshold()) {
                bigVIds.add(authorId);
            }
        }
        if (bigVIds.isEmpty()) return;
        if (bigVIds.size() > props.getMaxBigVMerge()) {
            log.debug("大V合并达到上限 {}，本轮跳过其余作者 userId={}", props.getMaxBigVMerge(), userId);
            bigVIds = bigVIds.subList(0, props.getMaxBigVMerge());
        }
        if (bigVIds.isEmpty()) return;
        // 一次查询取回所有大 V 的已发布笔记（按 id 倒序），内存按作者截取前 K 条
        List<Blog> candidates = blogMapper.selectList(
            com.baomidou.mybatisplus.core.toolkit.Wrappers.<Blog>lambdaQuery()
                .in(Blog::getUserId, bigVIds)
                .eq(Blog::getStatus, 1)
                .orderByDesc(Blog::getId));
        if (candidates == null) return;
        Map<Long, Integer> taken = new HashMap<>();
        for (Blog b : candidates) {
            if (b == null || b.getId() == null || b.getUserId() == null) continue;
            int n = taken.getOrDefault(b.getUserId(), 0);
            if (n >= props.getFeedBlogsPerAuthor()) continue;
            taken.put(b.getUserId(), n + 1);
            merged.add(b.getId());
        }
    }
}
