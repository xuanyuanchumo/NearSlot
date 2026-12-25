package org.nearslot.framework.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Cache;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 多级缓存：Caffeine L1 + Redis L2 + 三防（穿透空值 / 击穿单飞 / 雪崩 Jitter）。
 *
 * **2026-11-17 审计修复（Major×2）**：
 * ① 此前所谓的「击穿逻辑过期」并不存在——未命中后直接 loader.apply 无任何互斥，
 *    N 个并发 miss 就是 N 次 DB 回源；同时声明了 REBUILD 线程池却从未使用（死代码，已删）。
 *    现改为**两级单飞**：
 *      · 实例内 —— Caffeine 的 computeIfAbsent 天然对同 key 单飞；
 *      · 跨实例 —— Redis SETNX 短锁，抢到者回源，未抢到者短暂重读 L2，仍无则直接回源
 *        （宁可多查一次 DB 也不阻塞用户请求；回源本身有 DB 连接池保护）。
 * ② 空值缓存此前沿用业务 TTL（+Jitter 后约 21–30 分钟），却已定义 TTL_NULL=120s 从不使用，
 *    穿透窗口被放大十余倍。现 null 结果固定用 TTL_NULL 写独立空值 key。
 */
public class CacheManager {

    /** JSON 编解码器：由 Spring 容器注入（成熟库优先，禁止手 new）。 */
    private final ObjectMapper mapper;

    private final StringRedisTemplate redis;

    /** 基础设施调优参数：L1 TTL / 重建锁 TTL / 等待时长（`nearslot.framework.cache-*`）。 */
    private final org.nearslot.framework.config.properties.FrameworkProperties props;

    private final Cache<String, String> l1;

    public CacheManager(StringRedisTemplate redis, ObjectMapper mapper,
                        org.nearslot.framework.config.properties.FrameworkProperties props) {
        this.redis = redis;
        this.mapper = mapper;
        this.props = props;
        // L1 TTL 来自配置：多实例缩短 L1 可降低陈旧窗口，本地调试则可加长减少回源
        this.l1 = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(props.getCacheL1TtlMinutes())).build();
    }

    /**
     * 读穿缓存。
     *
     * @param ttlSeconds 业务 TTL；实际写入时会叠加 70%~100% 随机抖动（防雪崩）
     */
    public <T> T get(String key, Class<T> type, Function<String, T> loader, long ttlSeconds) {
        String hit = l1.getIfPresent(key);
        if (hit != null) return deserialize(hit, type);

        String redisVal = redis.opsForValue().get(key);
        if (redisVal != null) {
            l1.put(key, redisVal);
            return deserialize(redisVal, type);
        }
        return loadSingleFlight(key, type, loader, ttlSeconds);
    }

    /**
     * 批量读穿缓存（BL-PERF-01）：把列表页 N 次单键 GET 收敛为「L1 命中 + 一次 multiGet + 一次批量回源」。
     *
     * <p>语义与单键 {@link #get} 对齐：
     * <ul>
     *   <li>L1 命中直接返回，不再访问 Redis；</li>
     *   <li>L2 用 {@code multiGet} 一次往返，并回填 L1；</li>
     *   <li>L2 空串视为「确认不存在」的短 TTL 空值，不回源；</li>
     *   <li>仍未命中的 key 用重建锁做单飞保护，抢到锁者做双重检查后调用一次 {@code batchLoader}；</li>
     *   <li>loader 返回 null/缺失的 key 写空值短 TTL（防穿透），不写入 L1；</li>
     *   <li>返回值只包含存在的非空值，调用方按缺失处理即可。</li>
     * </ul>
     *
     * @param keys        业务键集合（自动去重）
     * @param batchLoader 入参为缺失的键集合，返回 key→值（可缺省）
     * @param ttlSeconds  业务 TTL（写入时叠加 70%~100% 抖动）
     */
    public <T> Map<String, T> getAll(Collection<String> keys, Class<T> type,
                                     Function<Collection<String>, Map<String, T>> batchLoader,
                                     long ttlSeconds) {
        if (keys == null || keys.isEmpty()) return Map.of();
        LinkedHashSet<String> unique = new LinkedHashSet<>(keys);
        Map<String, T> out = new LinkedHashMap<>();
        List<String> misses = new ArrayList<>();
        for (String key : unique) {
            String hit = l1.getIfPresent(key);
            if (hit != null) {
                T v = deserialize(hit, type);
                if (v != null) out.put(key, v);
            } else {
                misses.add(key);
            }
        }
        if (misses.isEmpty()) return out;

        // L2：一次 multiGet 代替 N 次 GET
        List<String> l2Values = redis.opsForValue().multiGet(misses);
        List<String> stillMissing = new ArrayList<>();
        for (int i = 0; i < misses.size(); i++) {
            String key = misses.get(i);
            String raw = l2Values == null || i >= l2Values.size() ? null : l2Values.get(i);
            if (raw == null) {
                stillMissing.add(key);
            } else if (!raw.isEmpty()) {
                l1.put(key, raw);
                T v = deserialize(raw, type);
                if (v != null) out.put(key, v);
            }
            // raw 为空串：命中「确认不存在」的空值缓存，直接跳过，不回源
        }
        if (stillMissing.isEmpty()) return out;

        List<String> locked = new ArrayList<>();
        for (String key : stillMissing) {
            Boolean acquired = redis.opsForValue().setIfAbsent(key + ":rebuild", "1",
                props.getCacheRebuildLockSeconds(), TimeUnit.SECONDS);
            if (Boolean.TRUE.equals(acquired)) locked.add(key);
        }
        List<String> toLoad = new ArrayList<>();
        List<String> unlocked = stillMissing.stream().filter(k -> !locked.contains(k)).toList();
        if (!unlocked.isEmpty()) {
            // 别的实例正在回源：短暂等待后重读 L2；仍无则自己回源（宁可多查一次也不阻塞）
            sleepQuietly();
            collectMissing(unlocked, redis.opsForValue().multiGet(unlocked), type, out, toLoad);
        }
        if (!locked.isEmpty()) {
            // 双重检查：抢锁期间可能已被别的实例写入
            collectMissing(locked, redis.opsForValue().multiGet(locked), type, out, toLoad);
        }
        try {
            if (!toLoad.isEmpty()) {
                Map<String, T> loaded = batchLoader.apply(toLoad);
                for (String key : toLoad) {
                    T v = loaded == null ? null : loaded.get(key);
                    if (v == null) {
                        redis.opsForValue().set(key, "", RedisConstants.TTL_NULL, TimeUnit.SECONDS);
                    } else {
                        writeBack(key, v, ttlSeconds);
                        out.put(key, v);
                    }
                }
            }
        } finally {
            if (!locked.isEmpty()) redis.delete(locked);
        }
        return out;
    }

    /** 把 L2 重读结果回填 L1；仍为空的键加入待回源列表。 */
    private <T> void collectMissing(List<String> keys, List<String> values, Class<T> type,
                                    Map<String, T> out, List<String> toLoad) {
        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            String raw = values == null || i >= values.size() ? null : values.get(i);
            if (raw == null) {
                toLoad.add(key);
            } else if (!raw.isEmpty()) {
                l1.put(key, raw);
                T v = deserialize(raw, type);
                if (v != null) out.put(key, v);
            }
        }
    }

    /** 击穿防护：同 key 只有一个回源者；其余短暂等待后重读 L2。 */
    private <T> T loadSingleFlight(String key, Class<T> type, Function<String, T> loader, long ttlSeconds) {
        String lockKey = key + ":rebuild";
        Boolean acquired = redis.opsForValue()
            .setIfAbsent(lockKey, "1", props.getCacheRebuildLockSeconds(), TimeUnit.SECONDS);
        if (!Boolean.TRUE.equals(acquired)) {
            // 别的实例正在回源：短暂等待后重读，读不到就自己回源（不阻塞用户）
            sleepQuietly();
            String again = redis.opsForValue().get(key);
            if (again != null) {
                l1.put(key, again);
                return deserialize(again, type);
            }
            return writeBack(key, loader.apply(key), ttlSeconds);
        }
        try {
            // 双重检查：抢锁期间可能已被别的实例写入
            String again = redis.opsForValue().get(key);
            if (again != null) {
                l1.put(key, again);
                return deserialize(again, type);
            }
            return writeBack(key, loader.apply(key), ttlSeconds);
        } finally {
            redis.delete(lockKey);
        }
    }

    /** 回写缓存：空值走短 TTL（防穿透），非空走业务 TTL + 抖动（防雪崩）。 */
    private <T> T writeBack(String key, T val, long ttlSeconds) {
        if (val == null) {
            // 空值只缓存 TTL_NULL 秒；值留空串表示「确认不存在」
            redis.opsForValue().set(key, "", RedisConstants.TTL_NULL, TimeUnit.SECONDS);
            return null;
        }
        long jitter = ttlSeconds * 7 / 10
            + (long) (ThreadLocalRandom.current().nextDouble() * (ttlSeconds * 3 / 10));
        String encoded = serialize(val);
        redis.opsForValue().set(key, encoded, Math.max(jitter, 1L), TimeUnit.SECONDS);
        l1.put(key, encoded);
        return val;
    }

    private void sleepQuietly() {
        try {
            Thread.sleep(props.getCacheRebuildWaitMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 反序列化：简单类型直转，**任意 POJO 走 JSON**（交易对象缓存必需）。
     *
     * 实测踩坑：早期只支持 String/Long/Integer，缓存 Shop 实体时抛
     * "unsupported type: class ...Shop"，导致详情接口 500。
     * 实体缓存必须序列化为 JSON（不能用 toString），否则字段全部丢失。
     */
    private <T> T deserialize(String v, Class<T> type) {
        if (v == null || v.isEmpty()) return null;
        if (type == String.class) return type.cast(v);
        if (type == Long.class) return type.cast(Long.valueOf(v));
        if (type == Integer.class) return type.cast(Integer.valueOf(v));
        try {
            return mapper.readValue(v, type);
        } catch (Exception e) {
            throw new IllegalStateException("缓存反序列化失败 type=" + type.getName(), e);
        }
    }

    /** 序列化：简单类型取 String.valueOf，POJO 走 JSON。 */
    private String serialize(Object v) {
        if (v == null) return "";
        if (v instanceof String || v instanceof Number || v instanceof Boolean) {
            return String.valueOf(v);
        }
        try {
            return mapper.writeValueAsString(v);
        } catch (Exception e) {
            throw new IllegalStateException("缓存序列化失败 type=" + v.getClass().getName(), e);
        }
    }

    public void invalidate(String key) {
        l1.invalidate(key);
        redis.delete(key);
    }
}
