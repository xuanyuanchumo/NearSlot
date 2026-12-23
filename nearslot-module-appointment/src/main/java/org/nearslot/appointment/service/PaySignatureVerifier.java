package org.nearslot.appointment.service;

import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * 支付回调网关签名校验（BL-PAY-01，P0 安全）。
 *
 * 背景：回调端点被 WebMvcConfig 显式排除在登录拦截之外（网关无用户会话），
 * 此前任何人都能 POST /payments/callback 把订单改成已支付 —— 可伪造支付成功。
 *
 * 协议（与主流收银网关一致的最小实现）：
 *   签名串 = orderId + "\n" + payNo + "\n" + timestamp
 *   X-Pay-Sign  = Hex(HMAC-SHA256(signingKey, 签名串))
 *   X-Pay-Ts    = Unix 秒级时间戳
 *
 * 校验规则：
 *  1. 未配置密钥（空/缺省）→ 回调**直接拒绝**（fail-closed，宁可不可用也不可伪造），
 *     与 ReconcileController「未配置 token 即禁用」同一取舍；
 *  2. 时间戳与服务器时间差超过 {@code nearslot.payment.callback-ttl-seconds}（默认 300s）→ 拒绝，防重放；
 *  3. HMAC 常量时间比较（MessageDigest.isEqual），防时序侧信道逐字节猜测。
 *
 * ADR-030：密钥与 TTL 走 `nearslot.payment.*` 配置（.env 注入），不写死常量。
 */
@Component
public class PaySignatureVerifier {

    /** 分隔符必须是 String：char 参与 `Long + char` 会做数值加法（'\n'=10），9+10=19 —— 单测曾抓到此 bug。 */
    private static final String SEP = "\n";

    @Value("${nearslot.payment.signing-key:}")
    private String signingKey;

    @Value("${nearslot.payment.callback-ttl-seconds:300}")
    private long callbackTtlSeconds;

    /** 校验回调签名；失败一律抛 40301，成功静默返回。 */
    public void verify(Long orderId, String payNo, String sign, String tsHeader) {
        if (signingKey == null || signingKey.isBlank()) {
            throw new BaseException(BaseCode.FORBIDDEN,
                "未配置 nearslot.payment.signing-key，支付回调已禁用");
        }
        if (sign == null || sign.isBlank() || tsHeader == null || tsHeader.isBlank()) {
            throw new BaseException(BaseCode.FORBIDDEN, "缺少支付回调签名头");
        }
        long ts;
        try {
            ts = Long.parseLong(tsHeader.trim());
        } catch (NumberFormatException e) {
            throw new BaseException(BaseCode.FORBIDDEN, "回调时间戳非法");
        }
        long now = System.currentTimeMillis() / 1000L;
        if (Math.abs(now - ts) > callbackTtlSeconds) {
            throw new BaseException(BaseCode.FORBIDDEN, "回调时间戳过期或超前（防重放）");
        }
        String expected = hmac(orderId + SEP + payNo + SEP + tsHeader.trim());
        if (!MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                sign.trim().getBytes(StandardCharsets.UTF_8))) {
            throw new BaseException(BaseCode.FORBIDDEN, "支付回调签名不匹配");
        }
    }

    private String hmac(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(
                signingKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(
                mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new BaseException(BaseCode.INTERNAL_ERROR, "签名计算失败");
        }
    }
}
