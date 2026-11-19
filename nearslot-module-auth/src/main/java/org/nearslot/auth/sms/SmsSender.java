package org.nearslot.auth.sms;

/**
 * 短信发送 SPI（BL-AUTH-01 / FR-1.1）。
 *
 * 设计（与 FileStorage SPI 同模式）：
 * - dev 缺省实现 {@link LogSmsSender}（日志模拟发送，验证码仍在响应体回显——
 *   由 `nearslot.sms.echo-code` 显式控制，生产必须 false）；
 * - 生产实现（阿里云/腾讯云短信）实现本接口并注册 Bean，
 *   `nearslot.sms.sender=cloud` 切换——业务代码（AuthController/LoginService）
 *   只依赖本抽象。
 * - 实现**绝不能抛异常中断登录主流程**：短信失败仅日志（登录主链路容错）。
 */
public interface SmsSender {

    /**
     * 发送验证码短信。
     *
     * @param phone 手机号
     * @param code  验证码（6 位）
     * @return true=已提交到短信通道 false=提交失败（已日志留痕）
     */
    boolean send(String phone, String code);
}
