package org.nearslot.auth.service;

import io.jsonwebtoken.Jwts;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.framework.cache.RedisConstants;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 双 Token + 版本号（ADR-002，PickNear 全套）。
 * 四键：login:token:access / login:token:refresh / token:version:valid / token:version:current。
 * 刷新不 bump version；改密/踢出才 bump。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TokenService {
    /** AT 有效期 30min；RT 7d。 */
    /** AT/RT 有效期外置到 `nearslot.auth.access-ttl-seconds / refresh-ttl-seconds`（ADR-002 基准值）。 */

    private final StringRedisTemplate redis;
    private final SecretKey jwtKey;
    private final org.nearslot.auth.mapper.UserRoleMapper userRoleMapper;
    /** 认证与风控参数（Token TTL 等）外置到 `nearslot.auth.*`。 */
    private final org.nearslot.auth.config.AuthProperties props;

    private DefaultRedisScript<Long> script(String text) {
        DefaultRedisScript<Long> s = new DefaultRedisScript<>();
        s.setScriptText(text);
        s.setResultType(Long.class);
        return s;
    }

    private static final String LOGIN_SET = "redis.call('SET',KEYS[1],ARGV[1],'EX',tonumber(ARGV[4])) "
        + "redis.call('SET',KEYS[2],ARGV[2],'EX',tonumber(ARGV[4])) "
        + "redis.call('SET',KEYS[3],ARGV[3],'EX',tonumber(ARGV[4])) "
        + "redis.call('SET',KEYS[4],ARGV[1],'EX',tonumber(ARGV[4])) return 200";

    /** 登录：签发 AT/RT 并四键原子写入。 */
    public TokenPair generateTokenPair(Long userId, Long version) {
        String at = buildAccessToken(userId, version);
        // RT 编码 userId，便于刷新时反查（RT 是 UUID 无内嵌信息）。
        // 格式 "userId:uuid"，服务端可解析；泄露风险与纯 UUID 等同（仍是不可猜测随机值）。
        String rt = userId + ":" + UUID.randomUUID();
        String v = String.valueOf(version);
        redis.execute(script(LOGIN_SET),
            List.of(RedisConstants.TOKEN_ACCESS + userId,
                    RedisConstants.TOKEN_REFRESH + userId,
                    RedisConstants.TOKEN_VERSION_VALID + userId,
                    RedisConstants.TOKEN_VERSION_CURRENT + userId),
            at, rt, v, String.valueOf(props.getRefreshTtlSeconds()));
        return new TokenPair(at, rt);
    }

    private String buildAccessToken(Long userId, Long version) {
        // 角色与归属写入 JWT（多租户平台 P0 安全）：管理端据此鉴权与数据隔离
        String role = "CONSUMER";
        Long shopId = null;
        try {
            var roles = userRoleMapper.selectList(
                com.baomidou.mybatisplus.core.toolkit.Wrappers.<org.nearslot.auth.entity.UserRole>lambdaQuery()
                    .eq(org.nearslot.auth.entity.UserRole::getUserId, userId));
            if (roles != null && !roles.isEmpty()) {
                // 签一个最高权限角色（演示用户同时有 CONSUMER/PLATFORM）
                var r = roles.stream()
                    .filter(x -> "PLATFORM".equals(x.getRole())).findFirst()
                    .orElse(roles.get(0));
                role = r.getRole();
                shopId = r.getShopId();
            }
        } catch (RuntimeException e) {
            // Token 签发不因角色查询失败而中断；默认 CONSUMER 最小权限
        }
        var b = Jwts.builder()
            .subject(String.valueOf(userId))
            .claim("version", version)
            .claim("role", role);
        if (shopId != null) b.claim("shopId", shopId);
        return b.issuedAt(new Date())
            .expiration(new Date(System.currentTimeMillis() + props.getAccessTtlSeconds() * 1000))
            .signWith(jwtKey)
            .compact();
    }

    /** 从 AT 取角色 claim。 */
    public String roleOf(String token) {
        Object v = claimOrNull(token, p -> p.get("role"));
        return v == null ? "CONSUMER" : String.valueOf(v);
    }

    /** 从 AT 取归属店铺 claim；无则 null。 */
    public Long shopIdOf(String token) {
        Object v = claimOrNull(token, p -> p.get("shopId"));
        if (v == null) return null;
        try {
            return Long.valueOf(String.valueOf(v));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 校验 AT 的 JWT 合法性（版本校验由拦截器读 Redis 完成）。 */
    public Long parseUserId(String token) {
        try {
            return verifyAndParse(token).userId();
        } catch (BaseException e) {
            // BL-FE-05：保留过期区分（verifyAndParse 已把 ExpiredJwtException 映射为 TOKEN_EXPIRED）
            throw e;
        } catch (RuntimeException e) {
            throw new BaseException(BaseCode.UNAUTHORIZED);
        }
    }

    /** 从 AT 中提取 version claim（用于版本一致性校验）。 */
    public long versionOf(String token) {
        try {
            return verifyAndParse(token).version();
        } catch (RuntimeException e) {
            throw new BaseException(BaseCode.UNAUTHORIZED);
        }
    }

    /**
     * 一次性解析并验签 AT 的全部身份声明（BL-PERF-01）。
     *
     * <p>原实现每个请求在拦截器里依次调用 parseUserId/versionOf/roleOf/shopIdOf，
     * 每次都是一次完整的 HMAC 验签 + JSON 反序列化（4 倍 CPU）。现解析一次得到
     * {@link AuthClaims}，拦截器直接取字段；原单值方法保留并复用同一解析逻辑，语义不变。
     */
    public AuthClaims verifyAndParse(String token) {
        try {
            io.jsonwebtoken.Claims p = Jwts.parser().verifyWith(jwtKey).build()
                .parseSignedClaims(token).getPayload();
            Long userId = Long.valueOf(p.getSubject());
            long version = p.get("version") == null ? -1L : Long.parseLong(String.valueOf(p.get("version")));
            Object role = p.get("role");
            Object shopId = p.get("shopId");
            Long shop = null;
            if (shopId != null) {
                try {
                    shop = Long.valueOf(String.valueOf(shopId));
                } catch (NumberFormatException ignored) {
                    // 非法 shopId claim 按无归属处理（与原 shopIdOf 的容错一致）
                }
            }
            return new AuthClaims(userId, version, role == null ? "CONSUMER" : String.valueOf(role), shop);
        } catch (io.jsonwebtoken.ExpiredJwtException e) {
            // BL-FE-05：AT 过期与其它非法凭证必须区分——过期可由 RT 静默续期，前端据此刷新。
            throw new BaseException(BaseCode.TOKEN_EXPIRED);
        } catch (RuntimeException e) {
            // 签名非法/结构损坏统一映射 UNAUTHORIZED（与 parseUserId/versionOf 契约一致）
            throw new BaseException(BaseCode.UNAUTHORIZED);
        }
    }

    /** 单次验签解析单个 claim（供 roleOf/shopIdOf 复用，避免重复代码）。 */
    private Object claimOrNull(String token, Function<io.jsonwebtoken.Claims, Object> extractor) {
        try {
            return extractor.apply(Jwts.parser().verifyWith(jwtKey).build()
                .parseSignedClaims(token).getPayload());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 验签后的 AT 身份声明（不可变值对象）。 */
    public record AuthClaims(Long userId, long version, String role, Long shopId) {}

    /** 版本一致性（Caffeine 快拒由拦截器加，此处为 Redis 终校验）。 */
    public boolean versionMatches(Long userId, long version) {
        String v = redis.opsForValue().get(RedisConstants.TOKEN_VERSION_VALID + userId);
        return v != null && Long.parseLong(v) == version;
    }

    /** 改密/踢出：bump version，旧 AT 立即失效。 */
    public long bumpVersion(Long userId) {
        String key = RedisConstants.TOKEN_VERSION_VALID + userId;
        Long v = redis.opsForValue().increment(key);
        redis.expire(key, RedisConstants.TTL_8D, TimeUnit.SECONDS);
        return v == null ? 1L : v;
    }

    /**
     * 刷新：旧 RT 换新 AT（FR-1.3）。
     *
     * **422 并发自愈**（PickNear ReadCurrentToken.lua 语义）：
     * 两个并发请求带同一旧 RT 时，只有一个能成功替换；
     * 另一个发现 currentToken 已被更新，返回 422 + 当前最新 AT，
     * 而不是报错 401 —— 避免前端因并发刷新被踢下线。
     *
     * @return 新 AT；若并发被顶替则返回当前最新 AT
     */
    public String refresh(Long userId, String oldRefreshToken) {
        // ============================================================
        // 安全红线（2026-11-17 审计修复，Blocker）：
        // 此前「RT 不匹配即回吐当前最新 AT」的分支可被**任意人**利用——
        // 只要拼出 "userId:随便写点什么" 的 Refresh-Token 头，
        // 就能拿到该用户的有效 AT（实测已复现账号接管，含 PLATFORM 角色）。
        //
        // 正确语义（对齐 refreshExpiredToken.lua 的三态）：
        //   ① RT 键不存在            -> 401 会话已失效
        //   ② RT 不匹配 且 已有新 AT -> 只有**持有该最新 AT** 的并发请求才自愈；
        //      而这里拿不到 AT，故一律 401。并发自愈改由前端"单飞刷新"承担
        //      （request.ts 已有 refreshPromise 单飞，重复自愈本就不必要）。
        //   ③ RT 匹配                -> 正常换发
        // 另：RT 必须与 Redis 中绑定值**逐字节相等**，杜绝前缀伪造。
        // ============================================================
        String rtKey = RedisConstants.TOKEN_REFRESH + userId;
        String currentRt = redis.opsForValue().get(rtKey);

        // ① RT 不存在：会话已失效，必须重新登录
        if (currentRt == null) {
            throw new BaseException(BaseCode.UNAUTHORIZED, "会话已失效，请重新登录");
        }

        // ② RT 不匹配：不是合法会话，绝不回吐 AT（安全优先于并发自愈）
        if (!MessageDigest.isEqual(
                currentRt.getBytes(StandardCharsets.UTF_8),
                oldRefreshToken.getBytes(StandardCharsets.UTF_8))) {
            log.warn("Refresh-Token 不匹配，拒绝换发 userId={}", userId);
            throw new BaseException(BaseCode.UNAUTHORIZED, "凭证与当前会话不匹配，请重新登录");
        }

        // ③ 正常刷新：刷新**不 bump version**（ADR-002 取舍，减少写冲突）
        String atKey = RedisConstants.TOKEN_ACCESS + userId;
        String curKey = RedisConstants.TOKEN_VERSION_CURRENT + userId;
        String version = redis.opsForValue().get(RedisConstants.TOKEN_VERSION_VALID + userId);
        long v = version == null ? 1L : Long.parseLong(version);
        String newAt = buildAccessToken(userId, v);
        redis.opsForValue().set(atKey, newAt, props.getAccessTtlSeconds(), TimeUnit.SECONDS);
        redis.opsForValue().set(curKey, newAt, props.getRefreshTtlSeconds(), TimeUnit.SECONDS);
        return newAt;
    }

    /** 从 RT 解析 userId（格式 "userId:uuid"）。 */
    public Long parseUserIdFromRefresh(String refreshToken) {
        if (refreshToken == null || !refreshToken.contains(":")) {
            throw new BaseException(BaseCode.UNAUTHORIZED, "Refresh-Token 格式非法");
        }
        try {
            return Long.valueOf(refreshToken.substring(0, refreshToken.indexOf(':')));
        } catch (NumberFormatException e) {
            throw new BaseException(BaseCode.UNAUTHORIZED, "Refresh-Token 格式非法");
        }
    }

    /** 登出：清理四键。 */
    public void logout(Long userId) {
        redis.delete(List.of(
            RedisConstants.TOKEN_ACCESS + userId,
            RedisConstants.TOKEN_REFRESH + userId,
            RedisConstants.TOKEN_VERSION_VALID + userId,
            RedisConstants.TOKEN_VERSION_CURRENT + userId));
    }

    public SecretKey jwtKeyFrom(String secret) {
        return io.jsonwebtoken.security.Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }

    /** 双 Token 载体。 */
    public record TokenPair(String accessToken, String refreshToken) {}
}
