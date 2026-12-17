package com.ba.analyzer.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

class AdminAuthFilterTest {

    @Test
    void allowsAllWhenPasswordNotConfigured() throws Exception {
        AppProperties props = new AppProperties();
        AdminAuthFilter filter = new AdminAuthFilter(props);

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/workflow/run");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void protectsMutatingEmailLogsAndForceRefreshWhenConfigured() throws Exception {
        AppProperties props = new AppProperties();
        props.getAuth().setUsername("admin");
        props.getAuth().setPassword("s3cr3t");
        AdminAuthFilter filter = new AdminAuthFilter(props);

        // 1) 未带凭证访问 POST / 邮件历史 / refresh=true|1|yes|on -> 401
        for (MockHttpServletRequest req : new MockHttpServletRequest[]{
                new MockHttpServletRequest("POST", "/api/workflow/run"),
                new MockHttpServletRequest("GET", "/api/workflow/email-logs"),
                refreshReq("/api/market/setup-scan", "true"),
                refreshReq("/api/market/setup-scan", "1"),
                refreshReq("/api/market/setup-scan", "yes"),
                refreshReq("/api/market/setup-scan", "on")
        }) {
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(401);
            assertThat(res.getHeader("WWW-Authenticate")).contains("Basic");
        }

        // 2) 只读页面查询与健康检查免鉴权放行
        for (MockHttpServletRequest req : new MockHttpServletRequest[]{
                new MockHttpServletRequest("GET", "/api/health"),
                new MockHttpServletRequest("GET", "/api/workflow/dashboard"),
                new MockHttpServletRequest("GET", "/api/market/setup-scan")
        }) {
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, res, chain);
            assertThat(res.getStatus()).isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
        }

        // 3) 携带正确 Basic Auth 或 Bearer Token 放行
        MockHttpServletRequest basicReq = new MockHttpServletRequest("POST", "/api/workflow/send-digest");
        String basic = Base64.getEncoder().encodeToString("admin:s3cr3t".getBytes(StandardCharsets.UTF_8));
        basicReq.addHeader("Authorization", "Basic " + basic);
        MockHttpServletResponse basicRes = new MockHttpServletResponse();
        MockFilterChain basicChain = new MockFilterChain();
        filter.doFilter(basicReq, basicRes, basicChain);
        assertThat(basicRes.getStatus()).isEqualTo(200);
        assertThat(basicChain.getRequest()).isNotNull();

        MockHttpServletRequest bearerReq = new MockHttpServletRequest("GET", "/api/workflow/email-logs");
        bearerReq.addHeader("Authorization", "Bearer s3cr3t");
        MockHttpServletResponse bearerRes = new MockHttpServletResponse();
        MockFilterChain bearerChain = new MockFilterChain();
        filter.doFilter(bearerReq, bearerRes, bearerChain);
        assertThat(bearerRes.getStatus()).isEqualTo(200);
        assertThat(bearerChain.getRequest()).isNotNull();
    }

    private static MockHttpServletRequest refreshReq(String uri, String value) {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", uri);
        r.setParameter("refresh", value);
        return r;
    }
}
