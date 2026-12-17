package com.ba.analyzer.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * 轻量管理鉴权过滤器：当配置了 {@code binance.auth.password} 时，保护所有写操作（POST）、
 * 邮件推送历史接口（含收件人邮箱）及强制全市场重扫（{@code refresh=true}）。
 *
 * <p>支持 HTTP Basic Auth（浏览器原生弹窗）与 {@code Authorization: Bearer <token>} / {@code X-Admin-Token}。
 * 口令留空时默认放行（兼容本地开发与已有单元测试）。
 */
@Component
@RequiredArgsConstructor
public class AdminAuthFilter extends OncePerRequestFilter {

    private final AppProperties appProperties;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        AppProperties.AuthConfig auth = appProperties.getAuth();
        String expectedPassword = auth != null && auth.getPassword() != null ? auth.getPassword().trim() : "";
        if (expectedPassword.isEmpty() || !requiresAuth(request)) {
            filterChain.doFilter(request, response);
            return;
        }

        String expectedUser = auth.getUsername() != null && !auth.getUsername().isBlank()
                ? auth.getUsername().trim() : "admin";

        if (isAuthorized(request, expectedUser, expectedPassword)) {
            filterChain.doFilter(request, response);
            return;
        }

        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader("WWW-Authenticate", "Basic realm=\"ba-analysis\"");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"status\":401,\"error\":\"Unauthorized\",\"message\":\"需要管理员认证\"}");
    }

    static boolean requiresAuth(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || !uri.startsWith("/api/")) return false;
        if ("/api/health".equals(uri)) return false;

        String method = request.getMethod();
        if ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method) || "DELETE".equalsIgnoreCase(method)) {
            return true;
        }
        if (uri.startsWith("/api/workflow/email-logs")) {
            return true;
        }
        String refresh = request.getParameter("refresh");
        return isTruthyBooleanParam(refresh);
    }

    /** 与 Spring StringToBooleanConverter 保持一致，防止 ?refresh=1 / yes / on 绕过鉴权。 */
    private static boolean isTruthyBooleanParam(String value) {
        if (value == null) return false;
        String v = value.trim();
        return "true".equalsIgnoreCase(v)
                || "1".equals(v)
                || "yes".equalsIgnoreCase(v)
                || "on".equalsIgnoreCase(v);
    }

    private static boolean isAuthorized(HttpServletRequest request, String expectedUser, String expectedPassword) {
        String tokenHeader = request.getHeader("X-Admin-Token");
        if (tokenHeader != null && constantTimeEquals(expectedPassword, tokenHeader.trim())) {
            return true;
        }
        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || authHeader.isBlank()) return false;

        if (authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = authHeader.substring(7).trim();
            return constantTimeEquals(expectedPassword, token);
        }
        if (authHeader.regionMatches(true, 0, "Basic ", 0, 6)) {
            try {
                byte[] decoded = Base64.getDecoder().decode(authHeader.substring(6).trim());
                String creds = new String(decoded, StandardCharsets.UTF_8);
                int idx = creds.indexOf(':');
                if (idx < 0) return false;
                String user = creds.substring(0, idx);
                String pass = creds.substring(idx + 1);
                return constantTimeEquals(expectedUser, user) && constantTimeEquals(expectedPassword, pass);
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
        return false;
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }
}
