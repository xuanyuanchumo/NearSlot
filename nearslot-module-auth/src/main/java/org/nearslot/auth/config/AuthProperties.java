package org.nearslot.auth.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 认证与风控参数（`nearslot.auth.*`）。
 *
 * **为什么外置**：Token 有效期、锁定窗口、失败阈值是**风控参数**，
 * 它们必须在被攻击时能快速收紧（例如临时把 max-fail-count 从 10 降到 3），
 * 而不是等一次发版。ADR-002 定的 30min/7d 是**基准值**，不是不可变事实。
 */
@Data
@Component
@ConfigurationProperties(prefix = "nearslot.auth")
public class AuthProperties {

    /** 访问令牌有效期（秒），默认 30 分钟。 */
    private long accessTtlSeconds = 30 * 60L;

    /** 刷新令牌有效期（秒），默认 7 天。 */
    private long refreshTtlSeconds = 7L * 24 * 3600;

    /** 账号维度失败计数窗口（秒），默认 1 天。 */
    private long failCountTtlSeconds = 86400L;

    /** 账号维度最大失败次数，超限锁定。 */
    private int maxFailCount = 10;

    /** 账号锁定窗口（秒），默认 30 分钟。 */
    private long loginLockTtlSeconds = 1800L;

    /** IP 维度失败计数窗口（秒），默认 60 秒。 */
    private long failIpTtlSeconds = 60L;

    /** IP 维度最大失败次数（滑动窗口内）。 */
    private int maxFailIp = 5;

    // ---- 短信（BL-AUTH-01 / FR-1.1）----

    /** 短信发送实现：log（dev 缺省，日志模拟）| cloud（生产真实网关，需注册实现 Bean）。 */
    private String smsSender = "log";

    /** 响应体是否回显验证码——dev 便利；生产必须 false（FR-1.1 安全要求）。 */
    private boolean smsEchoCode = true;

    /** 登录验证码有效期（秒）。 */
    private long loginCodeTtlSeconds = 300L;

    /**
     * 同一手机号下发验证码的最小间隔（秒）——BL-AUTH-03 短信轰炸防护。
     * 默认 60s，与验证码 TTL 同量级；设置 0 可关闭间隔限制（仅测试环境）。
     */
    private long codeSendIntervalSeconds = 60L;

    /** 同一手机号每 {@link #codeSendIntervalSeconds} 窗口内的最大下发次数。 */
    private int codeSendMaxPerWindow = 1;

    /** JWT 密钥最小字节数（安全下限，低于此值拒绝启动）。 */
    private int minSecretBytes = 32;

    // ---- Cookie / 反向代理（安全加固）----

    /**
     * Refresh-Token Cookie 是否带 Secure（仅 HTTPS 传输）。
     * 生产 HTTPS 必须为 true；本地 HTTP 联调默认 false。
     */
    private boolean cookieSecure = false;

    /**
     * 是否信任 X-Forwarded-For 头。仅当应用部署在可信反向代理（Nginx/网关）之后才应开启；
     * 应用可被直连时保持 false，避免客户端伪造 XFF 绕过按 IP 限流。
     */
    private boolean trustForwardedHeaders = false;

    /**
     * 可信代理层数（仅 trustForwardedHeaders=true 时生效）：
     * 取 XFF 中从右往左第 N 个地址作为客户端 IP，避免客户端自填的第一个值被采信。
     */
    private int trustedProxyHops = 1;

    // ---- 会员等级（FR-1.4 / ADR-029）----

    /**
     * Lv2..Lv10 的累计消费阈值（分），逗号分隔，必须严格递增；
     * 默认 100 元起升 Lv2，逐级翻倍至约 25600 元升 Lv10。
     */
    private long[] levelThresholdsCent = {
        10000L, 20000L, 40000L, 80000L, 160000L, 320000L, 640000L, 1280000L, 2560000L
    };
}
