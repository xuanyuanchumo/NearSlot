package org.nearslot.auth.interceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.auth.service.TokenService;
import org.nearslot.common.context.UserHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

/**
 * 鉴权 + 上下文装配（ADR-002）。
 *
 * **两级版本校验**（security/guidelines.md §1）：
 *   1. JWT 签名/过期校验（parseUserId）；
 *   2. **Redis 版本一致性校验**（versionMatches）——这一步是"改密踢出"的核心。
 *
 * 实测踩坑（严重安全缺陷）：此前只做第 1 步，不校验 version，
 * 导致改密后 bumpVersion 完全无效，旧 AT 仍可访问所有受保护接口，
 * "改密踢出"形同虚设。
 *
 * 响应头协议：X-Token-Refresh: ok|skipped|failed；401 带 X-Auth-Reason: superseded|no-session。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RefreshTokenInterceptor implements AsyncHandlerInterceptor {
    private final TokenService tokenService;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String auth = request.getHeader("authorization");
        if (auth == null || auth.isBlank()) {
            return true;   // 未带凭证：交给后续 LoginInterceptor 判定
        }
        String token = auth.startsWith("Bearer ") ? auth.substring(7).trim() : auth.trim();
        if (token.isEmpty() || "null".equalsIgnoreCase(token)) {
            return true;   // 防御：不下发 Bearer null
        }
        long start = System.currentTimeMillis();
        try {
            // BL-PERF-01：一次验签解析全部声明（原实现 parseUserId/versionOf/roleOf/shopIdOf
            // 各解析一次 JWT，同一请求 4 次 HMAC 验签 + JSON 反序列化）。解析失败抛 UNAUTHORIZED，
            // 由下方 catch 统一标记 no-session。
            TokenService.AuthClaims claims = tokenService.verifyAndParse(token);
            // 第 2 级：版本一致性（改密/踢出后旧 AT 立即失效）
            if (!tokenService.versionMatches(claims.userId(), claims.version())) {
                // 标记原因供 LoginInterceptor 精确响应（api/design.md $4 要求区分）
                request.setAttribute("nearslot.auth.reason", "superseded");
                log.info("凭证已被顶替（版本不一致）userId={}", claims.userId());
                return true;
            }
            UserHolder.set(claims.userId());
            // 多租户上下文：角色 + 归属店铺（供管理端鉴权与数据隔离）
            UserHolder.setRole(claims.role());
            UserHolder.setShopId(claims.shopId());
        } catch (org.nearslot.common.exception.BaseException e) {
            // BL-FE-05：AT 过期与其它非法凭证必须区分——
            // token-expired 可由前端静默刷新续期；no-session 才直接登出。
            // 用 request attribute 传递，最终由 LoginInterceptor 统一写响应头（避免被覆盖）。
            String reason = e.getCode() == org.nearslot.common.enums.BaseCode.TOKEN_EXPIRED
                ? "token-expired" : "no-session";
            request.setAttribute("nearslot.auth.reason", reason);
            log.debug("凭证解析失败 reason={} uri={}", reason, request.getRequestURI());
        } catch (RuntimeException e) {
            request.setAttribute("nearslot.auth.reason", "no-session");
        } finally {
            long cost = System.currentTimeMillis() - start;
            if (cost > 100) log.warn("auth interceptor slow: {}ms", cost);
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        UserHolder.clear();  // 防 Tomcat 线程复用污染
    }

    /**
     * 异步请求（SseEmitter）的清理钩子。
     *
     * **安全红线（2026-11-17 审计修复，Major）**：
     * 对异步请求，Spring 调的是 afterConcurrentHandlingStarted，**不调** afterCompletion，
     * 因此 SSE（AI 助手 /chat）结束后 UserHolder 从不清理；
     * Tomcat 线程复用时，下一个请求会在 RefreshTokenInterceptor 之前读到
     * 上一个用户的 userId/role（匿名请求被当成前一个用户）。
     * 这是越权与串号隐患，必须在异步起点显式清理。
     */
    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response,
                                               Object handler) {
        UserHolder.clear();
    }
}
