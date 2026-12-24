package org.nearslot.auth.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.auth.dto.LoginRequest;
import org.nearslot.auth.dto.LoginResponse;
import org.nearslot.auth.entity.User;
import org.nearslot.auth.entity.UserPhone;
import org.nearslot.auth.mapper.UserMapper;
import org.nearslot.auth.mapper.UserPhoneMapper;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.framework.cache.RedisConstants;
import org.nearslot.framework.ratelimit.RedissonRateLimiter;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 登录编排（FR-1.1 验证码 / FR-1.2 密码）。
 *
 * 防爆破严格对齐 PickNear `PasswordLoginStrategy` + `RedisConstants` 的精确语义：
 *   1. 账号锁 `login:lock:{phone}`（TTL 1800s）——锁定期内直接拒绝；
 *   2. 失败计数 `login:fail:count:{phone}`（TTL 86400s）——累计 ≥10 次即加锁并清零计数；
 *   3. IP 限频 `login:fail:ip:{ip}`（TTL 60s，上限 5）——常量已对齐，按 PickNear 现状
 *      未在主链路启用（其实现仅用账号维度），此处保留常量与能力，启用需另行 ADR。
 *   4. 登录成功即删除失败计数。
 *
 * 密码：BCrypt 校验；旧非 BCrypt 哈希登录成功后自动升级。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LoginService {

    /** 验证码原子消费：GET+DEL，防重复使用。 */
    /**
     * 常量 BCrypt 哈希（固定值，不对应任何真实口令）。
     * 用途：当账号不存在或哈希非 BCrypt 时也跑一次 matches，
     * 使「账号存在与否」无法通过响应时间差被枚举。
     */
    private static final String DUMMY_HASH =
        "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    private static final String CONSUME_CODE =
        "local v = redis.call('GET', KEYS[1]) "
        + "if not v then return 0 end "
        + "redis.call('DEL', KEYS[1]) "
        + "if v ~= ARGV[1] then return 0 end "
        + "return 1";

    /**
     * BL-AUTH-03：验证码下发频控——INCR + 首次 EXPIRE 原子（对齐本项目「INCR+EXPIRE 必须 Lua」约定）。
     * KEYS[1]=频控计数键；ARGV[1]=窗口秒数；ARGV[2]=窗口内最大次数。
     * 返回 1=允许下发，0=超频。
     */
    private static final String CODE_SEND_BUDGET =
        "local n = redis.call('INCR', KEYS[1]) "
        + "if n == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end "
        + "if n > tonumber(ARGV[2]) then return 0 end "
        + "return 1";

    private static final DefaultRedisScript<Long> CODE_SEND_BUDGET_SCRIPT =
        new DefaultRedisScript<>(CODE_SEND_BUDGET, Long.class);

    /** 中国大陆手机号格式：1[3-9] 开头 + 9 位数字。 */
    private static final java.util.regex.Pattern PHONE_PATTERN =
        java.util.regex.Pattern.compile("^1[3-9]\\d{9}$");

    private final UserPhoneMapper userPhoneMapper;
    private final UserMapper userMapper;
    private final TokenService tokenService;
    private final RedissonRateLimiter rateLimiter;
    private final StringRedisTemplate redis;
    private final BCryptPasswordEncoder passwordEncoder;
    /** 评审 C-004：风控参数此前写死在 RedisConstants，改 yaml 不生效；现统一读配置。 */
    private final org.nearslot.auth.config.AuthProperties authProps;

    /** 登录：按 type 分流密码 / 验证码。 */
    public LoginResponse login(LoginRequest req, String clientIp) {
        // ============================================================
        // 限流（2026-11-17 审计修复，Major）：
        // 此前只有一个 RateType.OVERALL 的全局 20 次/60 秒桶——
        //   · 挡不住针对**单账号**的爆破（换个账号就绕过）；
        //   · 全球 20 次打满后**全站无法登录**（可用性反被限流本身打挂）。
        // 现叠加账号维度频控（LOGIN_FAIL_IP 常量组已有，但此前从未使用），
        // 全局桶保留为总闸，账号桶做定向保护。
        // ============================================================
        if (!rateLimiter.tryAcquire("login")) {
            throw new BaseException(BaseCode.RATE_LIMITED);
        }
        String phone = req.getPhone();
        // 审计修复：此前 acquireAccountBudget 把 LOGIN_FAIL_IP 拼的是 phone（名为 IP 实为账号），
        // IP 维度限流从未真正生效。现拆为两道独立闸：
        //   · IP 维度：同一来源 IP 在窗口内最多 maxFailIp 次尝试（防撞库/广撒网）；
        //   · 账号维度：同一手机号在窗口内最多 maxFailIp 次尝试（防定向爆破）。
        if (!acquireBudget(RedisConstants.LOGIN_FAIL_IP + clientIp, clientIp, phone)) {
            log.warn("登录 IP 维度频控触发 phone={} ip={}", maskPhone(phone), clientIp);
            throw new BaseException(BaseCode.RATE_LIMITED, "操作过于频繁，请稍后再试");
        }
        if (!acquireBudget(RedisConstants.LOGIN_FAIL_IP + "acct:" + phone, clientIp, phone)) {
            log.warn("登录账号维度频控触发 phone={} ip={}", maskPhone(phone), clientIp);
            throw new BaseException(BaseCode.RATE_LIMITED, "操作过于频繁，请稍后再试");
        }
        String lockKey = RedisConstants.LOGIN_LOCK + phone;
        if (Boolean.TRUE.equals(redis.hasKey(lockKey))) {
            throw new BaseException(BaseCode.RATE_LIMITED, "账户已锁定，请 30 分钟后重试");
        }

        String type = req.getType() == null ? "password" : req.getType();
        UserPhone phoneRow = userPhoneMapper.selectOne(
            Wrappers.<UserPhone>lambdaQuery().eq(UserPhone::getPhone, phone));
        if (phoneRow == null) {
            recordFailure(phone);
            throw new BaseException(BaseCode.UNAUTHORIZED, "账号或密码错误");
        }
        User user = userMapper.selectById(phoneRow.getUserId());
        if (user == null) {
            recordFailure(phone);
            throw new BaseException(BaseCode.UNAUTHORIZED, "账号或密码错误");
        }

        if ("code".equals(type)) {
            verifyCode(phone, req.getCode());
        } else {
            verifyPassword(req, user);
        }
        // 登录成功清除失败计数（PickNear 同款）
        redis.delete(RedisConstants.LOGIN_FAIL_COUNT + phone);

        long version = tokenService.bumpVersion(user.getId());
        TokenService.TokenPair pair = tokenService.generateTokenPair(user.getId(), version);
        log.info("login ok userId={} level={} type={} ip={}", user.getId(), user.getLevel(), type, clientIp);
        LoginResponse res = new LoginResponse(
            pair.accessToken(), String.valueOf(user.getId()), user.getLevel(), pair.refreshToken());
        return res;
    }

    /** 密码校验：BCrypt 优先，旧哈希成功后自动升级。 */
    private void verifyPassword(LoginRequest req, User user) {
        String raw = req.getPassword();
        if (raw == null || raw.isBlank()) {
            recordFailure(req.getPhone());
            throw new BaseException(BaseCode.UNAUTHORIZED, "密码不能为空");
        }
        String stored = user.getPassword() == null ? "" : user.getPassword();
        // ============================================================
        // 安全红线（2026-11-17 审计修复，Major）：
        // 此前保留 `stored.equals(raw)` 明文兜底比较——一旦历史明文口令落库，
        // 等价于无哈希存储；且 String.equals 非常量时间，可被时序侧信道利用。
        //
        // 现改为：非 BCrypt 哈希一律走 dummy 校验后**拒绝登录**，强制重置密码。
        // BCrypt 分支的 matches 自带常量时间比较。
        // ============================================================
        boolean ok;
        if (stored.startsWith("$2")) {
            ok = passwordEncoder.matches(raw, stored);
        } else {
            // 对空/非 BCrypt 哈希也跑一次 BCrypt，避免"存储格式"通过响应时间泄露
            passwordEncoder.matches(raw, DUMMY_HASH);
            ok = false;
            log.warn("账号密码哈希格式非 BCrypt，已拒绝登录并要求重置 userId={}", user.getId());
        }

        if (!ok) {
            recordFailure(req.getPhone());
            throw new BaseException(BaseCode.UNAUTHORIZED, "账号或密码错误");
        }
        // 注意：不再做"旧哈希自动升级"——非 BCrypt 已直接拒绝登录（见上分支），
        // 能走到这里的必然是合法 BCrypt 哈希，无需迁移。
    }

    /** 验证码校验：Lua 原子消费。 */
    private void verifyCode(String phone, String code) {
        if (code == null || code.isBlank()) {
            recordFailure(phone);
            throw new BaseException(BaseCode.UNAUTHORIZED, "验证码不能为空");
        }
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(CONSUME_CODE);
        script.setResultType(Long.class);
        Long hit = redis.execute(script, List.of(RedisConstants.LOGIN_CODE + phone), code);
        if (hit == null || hit != 1L) {
            recordFailure(phone);
            throw new BaseException(BaseCode.UNAUTHORIZED, "验证码错误或已失效");
        }
    }

    /**
     * 频控闸（IP 与账号共用）：Redis INCR + 首次 EXPIRE，窗口内超过上限即拒绝。
     *
     * <p>为什么用 Redis INCR 而非内存计数：多实例部署时内存计数各算各的会放大配额；
     * Redis 计数跨实例一致。Redis 不可用时降级放行（限流是保护手段而非业务前提）。
     */
    private boolean acquireBudget(String key, String clientIp, String phone) {
        if (key == null || key.isBlank()) return true;
        try {
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redis.expire(key, authProps.getFailIpTtlSeconds(), TimeUnit.SECONDS);
            }
            return count == null || count <= authProps.getMaxFailIp();
        } catch (RuntimeException e) {
            log.warn("登录频控不可用，本次放行 phone={} ip={}", maskPhone(phone), clientIp);
            return true;
        }
    }

    /** 日志脱敏：手机号只保留前 3 位与后 2 位（security/guidelines.md §4 禁止明文落日志）。 */
    private static String maskPhone(String phone) {
        if (phone == null || phone.length() < 6) return "***";
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 2);
    }

    /**
     * 记一次失败（PickNear 精确语义）：
     * 计数 +1；首次设置 24h TTL；达 10 次则写锁(30min) 并清空计数。
     */
    private void recordFailure(String phone) {
        String failKey = RedisConstants.LOGIN_FAIL_COUNT + phone;
        Long fails = redis.opsForValue().increment(failKey);
        if (fails != null && fails == 1L) {
            redis.expire(failKey, authProps.getFailCountTtlSeconds(), TimeUnit.SECONDS);
        }
        if (fails != null && fails >= authProps.getMaxFailCount()) {
            redis.opsForValue().set(RedisConstants.LOGIN_LOCK + phone, "1",
                authProps.getLoginLockTtlSeconds(), TimeUnit.SECONDS);
            redis.delete(failKey);
            log.warn("账户连续登录失败被锁定 phone={}", phone);
        }
    }

    /**
     * 修改密码（FR-1.4）。
     *
     * 安全要点（security/guidelines.md $1）：
     *   1. 必须先校验原密码，防止会话被劫持后直接改密；
     *   2. 新密码 BCrypt 哈希存储；
     *   3. **改密必须 bump version**，让所有旧 AT 立即失效（"改密踢出"）；
     *   4. 改密后清理 RT，强制重新登录。
     *
     * 若只改密码不 bump，被盗 Token 仍可继续使用，改密形同虚设。
     */
    public void changePassword(Long userId, String oldPassword, String newPassword) {
        User user = userMapper.selectById(userId);
        if (user == null) throw new BaseException(BaseCode.NOT_FOUND, "用户不存在");

        String stored = user.getPassword() == null ? "" : user.getPassword();
        boolean ok = stored.startsWith("$2")
            ? passwordEncoder.matches(oldPassword, stored)
            : stored.equals(oldPassword);
        if (!ok) {
            recordFailure(String.valueOf(userId));
            throw new BaseException(BaseCode.UNAUTHORIZED, "原密码错误");
        }
        if (newPassword.equals(oldPassword)) {
            throw new BaseException(BaseCode.INTERNAL_ERROR, "新密码不能与原密码相同");
        }

        User upd = new User();
        upd.setId(userId);
        upd.setPassword(passwordEncoder.encode(newPassword));
        userMapper.updateById(upd);

        // 关键：bump version -> 所有旧 AT 失效；同时清 RT 强制重登
        tokenService.bumpVersion(userId);
        tokenService.logout(userId);
        log.info("密码修改成功，已踢出所有会话 userId={}", userId);
    }

    /** 下发验证码（写入 Redis 60s）。 */
    public void issueCode(String phone, String code) {
        // BL-AUTH-03：手机号格式校验（此前任意字符串都能触发下发，既浪费短信也污染 Redis）。
        if (!isPhoneFormatValid(phone)) {
            throw new BaseException(BaseCode.BAD_REQUEST, "手机号格式不正确");
        }
        // BL-AUTH-03：短信轰炸防护——用 SET NX EX 原子占位，同一手机号在
        // codeSendIntervalSeconds 窗口内最多下发 codeSendMaxPerWindow 次。
        // 采用「计数器 key」而非「占位 key」：允许窗口内少量重试（默认 1 次），
        // 且 INCR + EXPIRE 用 Lua 保证原子（避免非原子导致 key 永不过期）。
        acquireCodeSendBudget(phone);
        redis.opsForValue().set(RedisConstants.LOGIN_CODE + phone, code,
        authProps.getLoginCodeTtlSeconds(), TimeUnit.SECONDS);
   }

    /** 手机号格式校验（BL-AUTH-03）。 */
    private boolean isPhoneFormatValid(String phone) {
        return phone != null && PHONE_PATTERN.matcher(phone).matches();
    }

    /**
     * 验证码下发频控（BL-AUTH-03）。Redis 异常时 fail-open（发短信是保护手段，
     * 与限流同族：宁可偶发多发，也不能因 Redis 抖动让用户完全收不到验证码）；
     * 但正常路径下严格按窗口拦截。
     */
    private void acquireCodeSendBudget(String phone) {
        long interval = authProps.getCodeSendIntervalSeconds();
        int max = authProps.getCodeSendMaxPerWindow();
        if (interval <= 0 || max <= 0) return;   // 显式关闭（测试环境）
        try {
            Long ok = redis.execute(CODE_SEND_BUDGET_SCRIPT,
                List.of(RedisConstants.CODE_SEND_BUDGET + phone),
                String.valueOf(interval), String.valueOf(max));
            if (ok == null || ok != 1L) {
                throw new BaseException(BaseCode.RATE_LIMITED,
                    "验证码发送过于频繁，请 " + interval + " 秒后重试");
            }
        } catch (BaseException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("验证码频控不可用，本次放行 phone={} err={}", maskPhone(phone), e.toString());
        }
    }
}
