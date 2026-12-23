package org.nearslot.appointment.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.common.exception.BaseException;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 支付回调网关签名校验测试（BL-PAY-01，P0 安全）。
 *
 * backlog 验收要求的三种情形：签名缺失 / 签名错误 / 重放，外加：
 * 未配置密钥 fail-closed、合法回调通过、时间戳超窗拒绝。
 */
class PaySignatureVerifierTest {

    private static final String KEY = "test-gateway-signing-key";
    private PaySignatureVerifier verifier;

    @BeforeEach
    void setUp() {
        verifier = new PaySignatureVerifier();
        ReflectionTestUtils.setField(verifier, "signingKey", KEY);
        ReflectionTestUtils.setField(verifier, "callbackTtlSeconds", 300L);
    }

    private String sign(long orderId, String payNo, String ts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String payload = orderId + "\n" + payNo + "\n" + ts;
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("合法回调（签名+新鲜时间戳）通过")
    void validSignaturePasses() {
        String ts = String.valueOf(System.currentTimeMillis() / 1000L);
        assertDoesNotThrow(() -> verifier.verify(1001L, "PAY001", sign(1001L, "PAY001", ts), ts));
    }

    @Test
    @DisplayName("签名缺失 -> 拒绝")
    void missingSignRejected() {
        String ts = String.valueOf(System.currentTimeMillis() / 1000L);
        assertThrows(BaseException.class, () -> verifier.verify(1001L, "PAY001", null, ts));
        assertThrows(BaseException.class, () -> verifier.verify(1001L, "PAY001", "", ts));
    }

    @Test
    @DisplayName("时间戳缺失/非法 -> 拒绝")
    void missingOrBadTimestampRejected() {
        assertThrows(BaseException.class, () -> verifier.verify(1001L, "PAY001", sign(1001L, "PAY001", "123"), null));
        assertThrows(BaseException.class, () -> verifier.verify(1001L, "PAY001", sign(1001L, "PAY001", "abc"), "abc"));
    }

    @Test
    @DisplayName("签名错误 -> 拒绝（含篡改 orderId / payNo / 密钥）")
    void wrongSignatureRejected() {
        String ts = String.valueOf(System.currentTimeMillis() / 1000L);
        // 篡改参数
        assertThrows(BaseException.class, () -> verifier.verify(1002L, "PAY001", sign(1001L, "PAY001", ts), ts));
        assertThrows(BaseException.class, () -> verifier.verify(1001L, "PAY002", sign(1001L, "PAY001", ts), ts));
        // 篡改密钥（攻击者不知道真实 key）
        PaySignatureVerifier attacker = new PaySignatureVerifier();
        ReflectionTestUtils.setField(attacker, "signingKey", KEY);
        ReflectionTestUtils.setField(attacker, "callbackTtlSeconds", 300L);
        String forgedTs = String.valueOf(System.currentTimeMillis() / 1000L);
        String forged = sign(1001L, "PAY001", forgedTs);
        ReflectionTestUtils.setField(verifier, "signingKey", "real-secret-key");
        BaseException e = assertThrows(BaseException.class,
            () -> verifier.verify(1001L, "PAY001", forged, forgedTs));
        assertTrue(e.getMessage().contains("签名不匹配"));
    }

    @Test
    @DisplayName("重放（时间戳超窗 301s）-> 拒绝")
    void replayRejected() {
        String staleTs = String.valueOf(System.currentTimeMillis() / 1000L - 301L);
        assertThrows(BaseException.class,
            () -> verifier.verify(1001L, "PAY001", sign(1001L, "PAY001", staleTs), staleTs));
    }

    @Test
    @DisplayName("未配置密钥 -> fail-closed 拒绝（端点禁用）")
    void unconfiguredKeyFailsClosed() {
        PaySignatureVerifier v = new PaySignatureVerifier();
        ReflectionTestUtils.setField(v, "signingKey", "");
        ReflectionTestUtils.setField(v, "callbackTtlSeconds", 300L);
        BaseException e = assertThrows(BaseException.class,
            () -> v.verify(1001L, "PAY001", "any", "123"));
        assertTrue(e.getMessage().contains("禁用"));
    }
}
