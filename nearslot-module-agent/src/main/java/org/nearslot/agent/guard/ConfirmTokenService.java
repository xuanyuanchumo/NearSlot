package org.nearslot.agent.guard;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.framework.cache.RedisConstants;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 二次确认令牌（FR-5.2 / 双闸口之二）。
 *
 * 流程：CONFIRM 判定 -> 生成 token 存 Redis（TTL 300s）-> SSE 下发 confirm 事件
 *      -> 用户确认 -> 带 token 调用 -> 服务端校验并删除（一次性）。
 *
 * 安全要点：① token 一次性（校验后立即删）防重放；② TTL 300s 对齐 research/04；
 * ③ 绑定 userId，防他人窃取 token 后操作。
 *
 * BL-AI-03（2026-12-20）：**消费必须是原子的**。
 * 此前用 GET 后再 DEL 两步：两个并发 /confirm 可能同时 GET 到同一个令牌，
 * 都判定成功并各自执行一次被挂起的指令（确认令牌重放）。
 * 现改为单条 Lua 脚本原子完成「读值 → 校验归属 → DEL」：只有真正删掉令牌的那一次
 * 调用能拿到指令，其余并发调用一律返回 null。归属不符时不删除（不影响真正的持有者）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConfirmTokenService {

    /**
     * 原子消费脚本：KEYS[1]=令牌键，ARGV[1]=调用者 userId。
     * 返回：{@code nil} 表示不存在/归属不符（不删）；否则返回 "归属:指令" 并已 DEL。
     */
    private static final String CONSUME_SCRIPT =
        "local v = redis.call('GET', KEYS[1]) "
        + "if not v then return nil end "
        + "local i = string.find(v, ':', 1, true) "
        + "if not i or i <= 1 then return nil end "
        + "if string.sub(v, 1, i - 1) ~= ARGV[1] then return nil end "
        + "redis.call('DEL', KEYS[1]) "
        + "return v";

    private static final DefaultRedisScript<String> CONSUME =
        new DefaultRedisScript<>(CONSUME_SCRIPT, String.class);

    private final StringRedisTemplate redis;
    private final org.nearslot.agent.config.AgentProperties props;

    private String key(String token) {
        return RedisConstants.PREFIX + "agent:confirm:" + token;
    }

    /** 生成确认令牌，值为 userId:summary。 */
    public String issue(Long userId, String summary) {
        String token = UUID.randomUUID().toString().replace("-", "");
        redis.opsForValue().set(key(token), userId + ":" + summary,
            props.getConfirmTokenTtlSeconds(), TimeUnit.SECONDS);
        log.info("签发确认令牌 userId={} summary={}", userId, summary);
        return token;
    }

    /**
     * 原子消费令牌并返回被挂起的原始指令（一次性）。
     * 评审 D-002：只有 consume() 返回 bool 无法知道"要执行什么"，确认流程必然落空。
     *
     * @return 原始指令；令牌无效/归属不符/已消费（含并发竞争失败）返回 null
     */
    public String consumeAndGet(Long userId, String token) {
        if (token == null || token.isBlank()) return null;
        String v;
        try {
            v = redis.execute(CONSUME, List.of(key(token)), String.valueOf(userId));
        } catch (RuntimeException e) {
            // 脚本执行失败按「未通过」处理，绝不降级为放行
            log.warn("确认令牌原子消费失败 token={} err={}", token, e.toString());
            return null;
        }
        if (v == null) {
            log.debug("确认令牌无效/归属不符/已被消费 userId={}", userId);
            return null;
        }
        int idx = v.indexOf(':');
        return idx < 0 ? null : v.substring(idx + 1);
    }

    /** 消费令牌（一次性）。true=校验通过并已作废。语义与 {@link #consumeAndGet} 相同。 */
    public boolean consume(Long userId, String token) {
        return consumeAndGet(userId, token) != null;
    }
}
