package org.nearslot.auth.service;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** TokenService 单测：JWT 解析、刷新安全分支、生命周期（BL-TEST-01）。 */
class TokenServiceTest {

    private static final SecretKey KEY = Keys.hmacShaKeyFor(
        "test-jwt-secret-at-least-32-bytes-long-0123456789".getBytes(StandardCharsets.UTF_8));

    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private org.nearslot.auth.mapper.UserRoleMapper userRoleMapper;
    private TokenService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        userRoleMapper = mock(org.nearslot.auth.mapper.UserRoleMapper.class);
        service = new TokenService(redis, KEY, userRoleMapper,
            new org.nearslot.auth.config.AuthProperties());
    }

    private String token(long userId, String role, long version) {
        return Jwts.builder().subject(String.valueOf(userId))
            .claim("userId", userId).claim("role", role).claim("version", version)
            .issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + 60000))
            .signWith(KEY).compact();
    }

    @Test
    @DisplayName("parseUserId: 合法 token -> userId")
    void parseUserId() {
        assertEquals(1001L, service.parseUserId(token(1001L, "CONSUMER", 1)));
    }

    @Test
    @DisplayName("BL-FE-05: 过期 AT -> TOKEN_EXPIRED（区别于普通非法凭证，供前端静默刷新）")
    void parseExpiredTokenReturnsTokenExpired() {
        String expired = Jwts.builder().subject("1001")
            .claim("userId", 1001L).claim("role", "CONSUMER").claim("version", 1)
            .issuedAt(new Date(System.currentTimeMillis() - 120_000))
            .expiration(new Date(System.currentTimeMillis() - 60_000))
            .signWith(KEY).compact();

        BaseException ex = assertThrows(BaseException.class, () -> service.parseUserId(expired));

        assertEquals(BaseCode.TOKEN_EXPIRED, ex.getCode(), "过期必须返回 40103 而不是 40101");
    }

    @Test
    @DisplayName("BL-FE-05: 签名非法的 token -> 仍是 UNAUTHORIZED（不误导前端去刷新）")
    void parseTamperedTokenReturnsUnauthorized() {
        BaseException ex = assertThrows(BaseException.class,
            () -> service.parseUserId("not.a.jwt"));
        assertEquals(BaseCode.UNAUTHORIZED, ex.getCode());
    }

    @Test
    @DisplayName("roleOf: 从 JWT 取角色")
    void roleOf() {
        assertEquals("MERCHANT", service.roleOf(token(1001L, "MERCHANT", 1)));
    }

    @Test
    @DisplayName("versionOf: 从 JWT 取版本")
    void versionOf() {
        assertEquals(7L, service.versionOf(token(1001L, "CONSUMER", 7)));
    }

    @Test
    @DisplayName("shopIdOf: 从 JWT 取归属店铺；无 claim -> null")
    void shopIdOf() {
        String t = Jwts.builder().subject("1001").claim("shopId", 42L)
            .issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + 60000))
            .signWith(KEY).compact();
        assertEquals(42L, service.shopIdOf(t));
        assertNull(service.shopIdOf(token(1001L, "CONSUMER", 1)));
    }

    @Test
    @DisplayName("bumpVersion: Redis 自增并返回新版本号")
    void bumpVersion() {
        when(valueOps.increment(anyString())).thenReturn(5L);
        assertEquals(5L, service.bumpVersion(1001L));
        verify(redis).expire(anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("versionMatches: Redis 版本一致 -> true")
    void versionMatches() {
        when(valueOps.get(anyString())).thenReturn("5");
        assertTrue(service.versionMatches(1001L, 5L));
        assertFalse(service.versionMatches(1001L, 4L));
    }

    @Test
    @DisplayName("refresh: RT 不存在 -> 401")
    void refreshNoRt() {
        when(valueOps.get(anyString())).thenReturn(null);
        BaseException ex = assertThrows(BaseException.class,
            () -> service.refresh(1001L, "1001:abc"));
        assertEquals(BaseCode.UNAUTHORIZED, ex.getCode());
    }

    @Test
    @DisplayName("refresh: RT 不匹配 -> 401（防拼接伪造接管账号）")
    void refreshMismatchRejected() {
        when(valueOps.get(anyString())).thenReturn("1001:real-uuid");
        BaseException ex = assertThrows(BaseException.class,
            () -> service.refresh(1001L, "1001:attacker-fake"));
        assertEquals(BaseCode.UNAUTHORIZED, ex.getCode());
    }

    @Test
    @DisplayName("refresh: RT 匹配 -> 签发新 AT 并更新 Redis 双键")
    void refreshSuccess() {
        when(valueOps.get(anyString())).thenReturn("1001:rt-uuid", "5");
        String at = service.refresh(1001L, "1001:rt-uuid");
        assertNotNull(at);
        verify(valueOps, times(2)).set(anyString(), anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("parseUserIdFromRefresh: 非法格式 -> 401；合法 -> userId")
    void parseRefresh() {
        assertThrows(BaseException.class, () -> service.parseUserIdFromRefresh("no-colon"));
        assertThrows(BaseException.class, () -> service.parseUserIdFromRefresh("abc:uuid"));
        assertEquals(1001L, service.parseUserIdFromRefresh("1001:uuid"));
    }

    @Test
    @DisplayName("logout: 清理四键")
    void logoutDeletesFourKeys() {
        service.logout(1001L);
        verify(redis).delete(argThat((java.util.Collection<String> keys) -> keys.size() == 4));
    }

    @Test
    @DisplayName("jwtKeyFrom: 短密钥被拒绝（安全下限）")
    void jwtKeyFromRejectsShort() {
        assertThrows(RuntimeException.class, () -> service.jwtKeyFrom("short"));
    }

    @Test
    @DisplayName("generateTokenPair: 签发 AT + RT 并写 Redis")
    void generatePair() {
        var pair = service.generateTokenPair(1001L, 3L);
        assertNotNull(pair.accessToken());
        assertTrue(pair.refreshToken().startsWith("1001:"));
        verify(redis).execute(any(org.springframework.data.redis.core.script.RedisScript.class),
            anyList(), any(Object[].class));
    }

    @Test
    @DisplayName("verifyAndParse: 一次验签解析 userId/version/role/shopId（BL-PERF-01）")
    void parseClaimsReturnsAllFieldsInOnePass() {
        String t = Jwts.builder().subject("1001").claim("version", 7L)
            .claim("role", "MERCHANT").claim("shopId", 42L)
            .issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + 60000))
            .signWith(KEY).compact();

        TokenService.AuthClaims c = service.verifyAndParse(t);

        assertEquals(1001L, c.userId());
        assertEquals(7L, c.version());
        assertEquals("MERCHANT", c.role());
        assertEquals(42L, c.shopId());
    }

    @Test
    @DisplayName("verifyAndParse: 无 role/shopId 声明 -> 默认 CONSUMER + null（与旧单值方法语义一致）")
    void parseClaimsDefaults() {
        String t = Jwts.builder().subject("1001").claim("version", 1L)
            .issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + 60000))
            .signWith(KEY).compact();
        TokenService.AuthClaims c2 = service.verifyAndParse(t);
        assertEquals("CONSUMER", c2.role());
        assertNull(c2.shopId());
        assertEquals(1L, c2.version());
    }

    @Test
    @DisplayName("verifyAndParse: 伪造签名/过期 token -> BaseException(UNAUTHORIZED)")
    void parseClaimsRejectsInvalid() {
        String forged = token(1001L, "PLATFORM", 1) + "tampered";
        BaseException ex = assertThrows(BaseException.class, () -> service.verifyAndParse(forged));
        assertEquals(BaseCode.UNAUTHORIZED, ex.getCode());
    }

    @Test
    @DisplayName("verifyAndParse: 无 version claim -> -1（版本闸会拒绝，不抛解析异常）")
    void missingVersionDefaultsMinusOne() {
        String t = Jwts.builder().subject("1001").claim("role", "CONSUMER")
            .issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + 60000))
            .signWith(KEY).compact();
        assertFalse(service.versionMatches(1001L, service.verifyAndParse(t).version()));
        assertEquals(-1L, service.versionOf(t));
    }

    @Test
    @DisplayName("verifyAndParse: 非法 shopId claim -> null（不抛 500）")
    void invalidShopIdClaim() {
        String t = Jwts.builder().subject("1001").claim("version", 1).claim("shopId", "not-a-number")
            .issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + 60000))
            .signWith(KEY).compact();
        assertNull(service.shopIdOf(t));
        assertNull(service.verifyAndParse(t).shopId());
    }

    @Test
    @DisplayName("generateTokenPair: PLATFORM 角色优先并写入 shopId claim")
    void generatePairPicksPlatformRole() {
        var consumer = new org.nearslot.auth.entity.UserRole();
        consumer.setUserId(1001L);
        consumer.setRole("CONSUMER");
        var platform = new org.nearslot.auth.entity.UserRole();
        platform.setUserId(1001L);
        platform.setRole("PLATFORM");
        platform.setShopId(9L);
        when(userRoleMapper.selectList(any())).thenReturn(List.of(consumer, platform));

        var pair = service.generateTokenPair(1001L, 3L);
        var claims = service.verifyAndParse(pair.accessToken());

        assertEquals("PLATFORM", claims.role());
        assertEquals(9L, claims.shopId());
        assertEquals(3L, claims.version());
    }

    @Test
    @DisplayName("roleOf: 无 role claim 默认 CONSUMER；坏 token 也回落 CONSUMER（容错语义保留）")
    void roleFallbacks() {
        String noRole = Jwts.builder().subject("1001").claim("version", 1)
            .issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + 60000))
            .signWith(KEY).compact();
        assertEquals("CONSUMER", service.roleOf(noRole));
        assertEquals("CONSUMER", service.roleOf("bad-token"));
    }

    @Test
    @DisplayName("parseUserId/versionOf: 非法 token -> UNAUTHORIZED（不向外抛 JJWT 异常）")
    void invalidTokenMapsUnauthorized() {
        assertEquals(BaseCode.UNAUTHORIZED,
            assertThrows(BaseException.class, () -> service.parseUserId("bad-token")).getCode());
        assertEquals(BaseCode.UNAUTHORIZED,
            assertThrows(BaseException.class, () -> service.versionOf("bad-token")).getCode());
    }

    @Test
    @DisplayName("bumpVersion: INCR 返回 null 时回落 1（Redis 异常语义）")
    void bumpVersionNullFallback() {
        when(valueOps.increment(anyString())).thenReturn(null);
        assertEquals(1L, service.bumpVersion(1001L));
    }

    @Test
    @DisplayName("refresh: version 键缺失时按 1 签发（不清空会话）")
    void refreshMissingVersion() {
        when(valueOps.get(anyString())).thenReturn("1001:rt", (String) null);
        assertNotNull(service.refresh(1001L, "1001:rt"));
    }

    @Test
    @DisplayName("jwtKeyFrom: 合法长度密钥可构造")
    void jwtKeyFromAcceptsLongSecret() {
        assertNotNull(service.jwtKeyFrom("0123456789abcdef0123456789abcdef"));
    }
}
