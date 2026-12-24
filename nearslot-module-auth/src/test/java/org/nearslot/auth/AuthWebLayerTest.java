package org.nearslot.auth;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import jakarta.servlet.http.HttpServletRequest;
import org.nearslot.auth.controller.AuthController;
import org.nearslot.auth.interceptor.LoginInterceptor;
import org.nearslot.auth.service.LoginService;
import org.nearslot.auth.service.TokenService;
import org.nearslot.common.context.UserHolder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 认证 Web 层单测（BL-TEST-01）：拦截器放行/拦截 + 登录控制器契约。 */
class AuthWebLayerTest {

    @AfterEach
    void clean() { UserHolder.clear(); }

    private final LoginInterceptor loginInterceptor = new LoginInterceptor();

    @Test
    @DisplayName("LoginInterceptor: 公开 GET 路径匿名放行")
    void publicGetAllowed() throws Exception {
        var req = new MockHttpServletRequest("GET", "/api/v1/slots");
        var resp = new MockHttpServletResponse();
        assertTrue(loginInterceptor.preHandle(req, resp, new Object()));
        assertEquals(200, resp.getStatus());
    }

    @Test
    @DisplayName("LoginInterceptor: 未登录访问非公开路径 -> 401 + X-Auth-Reason")
    void privatePathBlocked() throws Exception {
        var req = new MockHttpServletRequest("GET", "/api/v1/appointments");
        var resp = new MockHttpServletResponse();
        assertFalse(loginInterceptor.preHandle(req, resp, new Object()));
        assertEquals(401, resp.getStatus());
        assertEquals("no-session", resp.getHeader("X-Auth-Reason"));
    }

    @Test
    @DisplayName("LoginInterceptor: 已登录放行")
    void loggedInAllowed() throws Exception {
        UserHolder.set(1001L);
        var req = new MockHttpServletRequest("GET", "/api/v1/appointments");
        var resp = new MockHttpServletResponse();
        assertTrue(loginInterceptor.preHandle(req, resp, new Object()));
    }

    @Test
    @DisplayName("LoginInterceptor: 白名单按 GET 放行，POST /slots 仍需登录")
    void publicPostBlocked() throws Exception {
        var req = new MockHttpServletRequest("POST", "/api/v1/slots");
        var resp = new MockHttpServletResponse();
        assertFalse(loginInterceptor.preHandle(req, resp, new Object()));
        assertEquals(401, resp.getStatus());
    }

    @Test
    @DisplayName("BL-AUTH-02：/blogs/mine 与 /reviews/mine 虽在公开前缀下，匿名必须 401")
    void privateMinePathsBlockedAnonymously() throws Exception {
        for (String path : new String[]{"/api/v1/blogs/mine", "/api/v1/reviews/mine"}) {
            var req = new MockHttpServletRequest("GET", path);
            var resp = new MockHttpServletResponse();
            assertFalse(loginInterceptor.preHandle(req, resp, new Object()),
                "匿名访问 " + path + " 必须被拦截");
            assertEquals(401, resp.getStatus(), path);
            assertEquals("no-session", resp.getHeader("X-Auth-Reason"), path);
        }
    }

    @Test
    @DisplayName("BL-AUTH-02：已登录访问 /blogs/mine 与 /reviews/mine 放行")
    void privateMinePathsAllowedWhenLoggedIn() throws Exception {
        UserHolder.set(1001L);
        for (String path : new String[]{"/api/v1/blogs/mine", "/api/v1/reviews/mine"}) {
            var req = new MockHttpServletRequest("GET", path);
            var resp = new MockHttpServletResponse();
            assertTrue(loginInterceptor.preHandle(req, resp, new Object()), path);
        }
    }

    @Test
    @DisplayName("BL-AUTH-02：公开前缀下其它只读子路径仍匿名放行（不误伤 /blogs/hot、/reviews/technicians/1）")
    void publicPrefixOtherPathsStillOpen() throws Exception {
        for (String path : new String[]{"/api/v1/blogs/hot", "/api/v1/blogs/5001",
                "/api/v1/reviews/technicians/1", "/api/v1/reviews/shops/1"}) {
            var req = new MockHttpServletRequest("GET", path);
            var resp = new MockHttpServletResponse();
            assertTrue(loginInterceptor.preHandle(req, resp, new Object()), path);
        }
    }

    @Test
    @DisplayName("AuthController: login 响应写 X-Token-Refresh 头")
    void loginSetsRefreshHeader() {
        var loginService = mock(LoginService.class);
        var tokenService = mock(TokenService.class);
        var controller = new AuthController(loginService,
            new org.nearslot.auth.sms.LogSmsSender(), tokenService,
            new org.nearslot.auth.config.AuthProperties());
        var req = new org.nearslot.auth.dto.LoginRequest();
        req.setPhone("13800138000");
        req.setPassword("pass12345");
        var res = new org.nearslot.auth.dto.LoginResponse("at", "1001", 1, "1001:rt-uuid");
        when(loginService.login(any(), anyString())).thenReturn(res);

        var resp = new MockHttpServletResponse();
        var result = controller.login(req, new MockHttpServletRequest(), resp);

        assertEquals("ok", result.getCode() == 200 ? "ok" : "bad");
        assertEquals("ok", resp.getHeader("X-Token-Refresh"));
    }

    @Test
    @DisplayName("审计修复：默认不信任 X-Forwarded-For，取 remoteAddr（防伪造 XFF 绕过 IP 限流）")
    void clientIpIgnoresXffByDefault() throws Exception {
        var controller = new AuthController(mock(LoginService.class),
            new org.nearslot.auth.sms.LogSmsSender(), mock(TokenService.class),
            new org.nearslot.auth.config.AuthProperties());
        var req = new MockHttpServletRequest();
        req.setRemoteAddr("10.0.0.7");
        req.addHeader("X-Forwarded-For", "1.2.3.4");
        var m = AuthController.class.getDeclaredMethod("clientIp", HttpServletRequest.class);
        m.setAccessible(true);
        assertEquals("10.0.0.7", m.invoke(controller, req));
    }

    @Test
    @DisplayName("审计修复：可信反代开启后从 XFF 右侧取客户端 IP，不采信客户端自填的左侧值")
    void clientIpUsesRightmostTrustedHopWhenEnabled() throws Exception {
        var props = new org.nearslot.auth.config.AuthProperties();
        props.setTrustForwardedHeaders(true);
        props.setTrustedProxyHops(1);
        var controller = new AuthController(mock(LoginService.class),
            new org.nearslot.auth.sms.LogSmsSender(), mock(TokenService.class), props);
        var req = new MockHttpServletRequest();
        req.setRemoteAddr("10.0.0.1");
        // 客户端伪造 1.2.3.4，真实链路最后一跳是 203.0.113.9
        req.addHeader("X-Forwarded-For", "1.2.3.4, 203.0.113.9");
        var m = AuthController.class.getDeclaredMethod("clientIp", HttpServletRequest.class);
        m.setAccessible(true);
        assertEquals("203.0.113.9", m.invoke(controller, req));
    }

    @Test
    @DisplayName("审计修复：Cookie Secure 跟随 nearslot.auth.cookie-secure 配置（生产 HTTPS 可开启）")
    void cookieSecureFollowsConfig() {
        var props = new org.nearslot.auth.config.AuthProperties();
        props.setCookieSecure(true);
        var loginService = mock(LoginService.class);
        var controller = new AuthController(loginService,
            new org.nearslot.auth.sms.LogSmsSender(), mock(TokenService.class), props);
        var req = new org.nearslot.auth.dto.LoginRequest();
        req.setPhone("13800138000");
        req.setPassword("pass12345");
        when(loginService.login(any(), anyString()))
            .thenReturn(new org.nearslot.auth.dto.LoginResponse("at", "1001", 1, "1001:rt-uuid"));
        var resp = new MockHttpServletResponse();

        controller.login(req, new MockHttpServletRequest(), resp);

        String setCookie = resp.getHeader("Set-Cookie");
        assertNotNull(setCookie);
        assertTrue(setCookie.contains("Secure"), "配置开启时 Cookie 必须带 Secure：" + setCookie);
        assertTrue(setCookie.contains("HttpOnly"));
    }
}
