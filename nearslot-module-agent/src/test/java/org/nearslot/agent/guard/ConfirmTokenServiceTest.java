package org.nearslot.agent.guard;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 确认令牌单测（FR-5.2：TTL 300s + 一次性 + 归属校验）。
 *
 * BL-AI-03：消费已改为 Lua 原子脚本（读值→校验归属→DEL 在 Redis 单线程内一次完成），
 * 因此测试 mock 的是 redis.execute(script, keys, args) 这一原子入口。
 */
class ConfirmTokenServiceTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private ConfirmTokenService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        service = new ConfirmTokenService(redis, new org.nearslot.agent.config.AgentProperties());
    }

    @SuppressWarnings("unchecked")
    private void stubExecute(String returned) {
        when(redis.execute(any(RedisScript.class), anyList(), any())).thenReturn(returned);
    }

    @Test
    @DisplayName("签发令牌写入 Redis 且 TTL=300s")
    void issueStoresWithTtl() {
        String token = service.issue(1001L, "取消预约 3001");
        assertNotNull(token);
        verify(valueOps).set(contains(token), eq("1001:取消预约 3001"), eq(300L), eq(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("原子消费成功 -> 返回原始指令（令牌已被 Lua 删除）")
    void consumeAndGetReturnsInstruction() {
        stubExecute("1001:取消预约 3001");

        String instruction = service.consumeAndGet(1001L, "tok123");

        assertEquals("取消预约 3001", instruction, "必须返回被挂起的原始指令（含冒号内容不截断）");
        verify(redis).execute(any(RedisScript.class), eq(List.of("nearslot:agent:confirm:tok123")), eq("1001"));
        // 不再走「先 GET 再 DEL」的非原子两步
        verify(redis, never()).delete(anyString());
        verify(valueOps, never()).get(anyString());
    }

    @Test
    @DisplayName("consume 布尔语义：有返回值为 true，null 为 false")
    void consumeBooleanSemantics() {
        stubExecute("1001:取消预约");
        assertTrue(service.consume(1001L, "tok123"));

        stubExecute(null);
        assertFalse(service.consume(1001L, "tok123"));
    }

    @Test
    @DisplayName("令牌不存在/已过期/并发竞争失败（Lua 返回 nil）-> 拒绝")
    void consumeRejectsMissing() {
        stubExecute(null);
        assertNull(service.consumeAndGet(1001L, "tok123"));
        assertFalse(service.consume(1001L, "tok123"));
    }

    @Test
    @DisplayName("归属不符 -> Lua 返回 nil，拒绝（且脚本不删除令牌）")
    void consumeRejectsWrongOwner() {
        // 真实脚本中归属不符直接 return nil 且不 DEL；此处模拟该返回值
        stubExecute(null);
        assertNull(service.consumeAndGet(1001L, "tok123"));
        // 传入的归属参数必须是调用者自己的 userId
        verify(redis).execute(any(RedisScript.class), anyList(), eq("1001"));
    }

    @Test
    @DisplayName("空令牌 -> 直接拒绝，不触碰 Redis")
    void consumeRejectsBlank() {
        assertNull(service.consumeAndGet(1001L, null));
        assertNull(service.consumeAndGet(1001L, "  "));
        assertFalse(service.consume(1001L, null));
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any());
    }

    @Test
    @DisplayName("Redis 执行异常 -> fail-closed 返回 null，不降级放行")
    void consumeFailsClosedOnRedisError() {
        when(redis.execute(any(RedisScript.class), anyList(), any()))
            .thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("down"));

        assertNull(service.consumeAndGet(1001L, "tok123"));
    }
}
