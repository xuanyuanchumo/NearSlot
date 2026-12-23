package org.nearslot.appointment.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.nearslot.appointment.service.PaymentService;
import org.nearslot.common.Result;
import org.springframework.web.bind.annotation.*;

/**
 * 支付回调接口（FR-4.2）。
 *
 * 安全（BL-PAY-01）：端点在 WebMvcConfig 中免登录拦截（网关无用户会话），
 * 因此必须携带网关 HMAC 签名：X-Pay-Sign / X-Pay-Ts，由
 * {@link org.nearslot.appointment.service.PaySignatureVerifier} fail-closed 校验 ——
 * 未配置密钥或签名不匹配一律 40301，伪造回调无法把订单改成已支付。
 */
@Tag(name = "支付", description = "支付回调（FR-4.2）")
@RestController
@RequestMapping("/api/v1/payments")
@RequiredArgsConstructor
public class PaymentController {

    private final PaymentService paymentService;
    private final org.nearslot.appointment.service.PaySignatureVerifier signatureVerifier;

    @Operation(summary = "支付成功回调", description = "需网关 HMAC 签名；幂等；订单已取消时转退款")
    @PostMapping("/callback")
    public Result<String> callback(@RequestBody PayCallbackRequest req,
                                   @RequestHeader(value = "X-Pay-Sign", required = false) String sign,
                                   @RequestHeader(value = "X-Pay-Ts", required = false) String ts) {
        signatureVerifier.verify(req.getOrderId(), req.getPayNo(), sign, ts);
        PaymentService.PayResult r = paymentService.onPaid(req.getOrderId(), req.getPayNo());
        return Result.ok(r.name());
    }

    @Data
    public static class PayCallbackRequest {
        @NotNull(message = "orderId 不能为空")
        private Long orderId;
        @NotBlank(message = "payNo 不能为空")
        private String payNo;
    }
}
