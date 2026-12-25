package org.nearslot.auth.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.auth.config.AuthProperties;
import org.nearslot.framework.ratelimit.RedissonRateLimiter;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 评审 C-004：证明 auth 风控参数**改配置即改行为**，
 * 而不是"属性类能绑定 + 生产零消费"的假门禁。
 */
class LoginServiceConfigBehaviorTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private AuthProperties props;
    private LoginService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        // BL-AUTH-03：验证码频控 Lua 默认放行（返回 1），避免影响既有 issueCode 用例。
        // 注意：必须显式声明 <Long> 以匹配 execute 的泛型重载（裸 any() 推断为 Object 不匹配）。
        org.mockito.Mockito.<Long>when(redis.execute(
            org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
            org.mockito.ArgumentMatchers.<String>anyList(),
            any(), any())).thenReturn(1L);
        props = new AuthProperties();
        service = new LoginService(
            mock(org.nearslot.auth.mapper.UserPhoneMapper.class),
            mock(org.nearslot.auth.mapper.UserMapper.class),
            mock(TokenService.class),
            mock(RedissonRateLimiter.class),
            redis,
            new BCryptPasswordEncoder(),
            props);
    }

    @Test
    @DisplayName("max-fail-ip=2：窗口内失败计数达 2 才拦截（成功登录不计入频控）")
    void accountBudgetFollowsConfig() throws Exception {
        props.setMaxFailIp(2);
        when(valueOps.get(anyString())).thenReturn("0", "1", "2");
        var m = LoginService.class.getDeclaredMethod("isBudgetExceeded", String.class);
        m.setAccessible(true);

        String key = org.nearslot.framework.cache.RedisConstants.LOGIN_FAIL_IP + "10.0.0.7";
        assertFalse((Boolean) m.invoke(service, key), "0 次失败应放行");
        assertFalse((Boolean) m.invoke(service, key), "1 次失败（<2）应放行");
        assertTrue((Boolean) m.invoke(service, key), "2 次失败（>=2）应拦截");
    }

    @Test
    @DisplayName("审计修复：IP 与账号频控键互相独立（IP 维度真正按 IP 计数）")
    void ipAndAccountBudgetsUseDistinctKeys() throws Exception {
        props.setMaxFailIp(5);
        when(valueOps.increment(anyString())).thenReturn(1L);
        var m = LoginService.class.getDeclaredMethod("recordFailure", String.class, String.class);
        m.setAccessible(true);

        m.invoke(service, "13800138000", "10.0.0.7");

        verify(valueOps).increment(org.nearslot.framework.cache.RedisConstants.LOGIN_FAIL_IP + "10.0.0.7");
        verify(valueOps).increment(org.nearslot.framework.cache.RedisConstants.LOGIN_FAIL_IP + "acct:13800138000");
        verify(valueOps).increment(org.nearslot.framework.cache.RedisConstants.LOGIN_FAIL_COUNT + "13800138000");
    }

    @Test
    @DisplayName("login-code-ttl-seconds 配置被验证码下发真正使用")
    void codeTtlFollowsConfig() {
        props.setLoginCodeTtlSeconds(42);

        service.issueCode("13800138000", "123456");

        verify(valueOps).set(
            eq(org.nearslot.framework.cache.RedisConstants.LOGIN_CODE + "13800138000"),
            eq("123456"), eq(42L), eq(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("BL-AUTH-03：非法手机号格式 -> 40001，不写 Redis")
    void rejectsInvalidPhoneFormat() {
        for (String bad : new String[]{null, "", "abc", "12345", "12800138000", "1380013800"}) {
            var ex = assertThrows(org.nearslot.common.exception.BaseException.class,
                () -> service.issueCode(bad, "123456"));
            assertEquals(org.nearslot.common.enums.BaseCode.BAD_REQUEST, ex.getCode());
        }
        verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("BL-AUTH-03：频控命中（Lua 返回 0）-> 42901，不写验证码")
    void rejectsWhenCodeBudgetExhausted() {
        org.mockito.Mockito.doReturn(0L).when(redis).execute(
            org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
            org.mockito.ArgumentMatchers.<String>anyList(),
            any(), any());

        var ex = assertThrows(org.nearslot.common.exception.BaseException.class,
            () -> service.issueCode("13800138000", "123456"));

        assertEquals(org.nearslot.common.enums.BaseCode.RATE_LIMITED, ex.getCode());
        verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("BL-AUTH-03：合法手机号 + 频控放行 -> 正常写验证码")
    void allowsValidPhoneWhenBudgetOk() {
        assertDoesNotThrow(() -> service.issueCode("13800138000", "654321"));
        verify(valueOps).set(
            eq(org.nearslot.framework.cache.RedisConstants.LOGIN_CODE + "13800138000"),
            eq("654321"), anyLong(), eq(TimeUnit.SECONDS));
    }
}
