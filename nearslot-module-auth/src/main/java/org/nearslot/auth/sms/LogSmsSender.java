package org.nearslot.auth.sms;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 日志模拟短信发送（dev 缺省实现，BL-AUTH-01）。
 *
 * 仅日志留痕（含验证码——dev 便利）；生产必须实现真实通道
 * 并将 nearslot.sms.echo-code=false（响应体不回显验证码）。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "nearslot.sms.sender", havingValue = "log", matchIfMissing = true)
public class LogSmsSender implements SmsSender {

    @Override
    public boolean send(String phone, String code) {
        log.info("[SMS-DEV] 验证码已发送 phone={} code={}（生产请接入真实短信网关）", phone, code);
        return true;
    }
}
