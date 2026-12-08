package com.papertrace.business.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class LoginRateLimitFilterTest {
    /** 同一账号受限时其他账号仍可登录，来源总量也受限。 */
    @Test
    void accountAndSourceLimitsExpire() throws Exception {
        var clock = new AtomicLong();
        var filter = new LoginRateLimitFilter("", 2, 3, 60, clock::get);
        assertThat(login(filter, "192.0.2.1", "owner", null).getStatus()).isEqualTo(200);
        assertThat(login(filter, "192.0.2.1", " OWNER ", null).getStatus()).isEqualTo(200);
        clock.set(TimeUnit.SECONDS.toNanos(45));
        var limited = login(filter, "192.0.2.1", "owner", null);
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader("Retry-After")).isEqualTo("15");
        assertThat(login(filter, "192.0.2.1", "member", null).getStatus()).isEqualTo(200);
        assertThat(login(filter, "192.0.2.1", "other", null).getStatus()).isEqualTo(429);
        assertThat(login(filter, "192.0.2.2", "owner", null).getStatus()).isEqualTo(200);
        clock.set(TimeUnit.SECONDS.toNanos(60));
        assertThat(login(filter, "192.0.2.1", "owner", null).getStatus()).isEqualTo(200);
    }

    /** 转发来源只在连接确实来自配置代理时生效。 */
    @Test
    void forwardedSourceRequiresTrustedPeer() throws Exception {
        var filter = new LoginRateLimitFilter("127.0.0.1", 1, 2, 60, () -> 0L);
        assertThat(login(filter, "127.0.0.1", "owner", "192.0.2.1").getStatus()).isEqualTo(200);
        assertThat(login(filter, "127.0.0.1", "owner", "192.0.2.1").getStatus()).isEqualTo(429);
        assertThat(login(filter, "127.0.0.1", "owner", "192.0.2.2").getStatus()).isEqualTo(200);
        assertThat(login(filter, "192.0.2.3", "owner", "192.0.2.4").getStatus()).isEqualTo(200);
        assertThat(login(filter, "192.0.2.3", "owner", "192.0.2.5").getStatus()).isEqualTo(429);
    }

    /** 无未过期记录可回收时，限制新来源占用内存。 */
    @Test
    void capsNumberOfActiveSources() {
        var clock = new AtomicLong();
        var filter = new LoginRateLimitFilter("", 1, 1, 10, clock::get);
        for (int i = 0; i < 4096; i++) assertThat(filter.reserve("fixture-" + i, "owner")).isZero();
        assertThat(filter.reserve("overflow", "owner")).isEqualTo(10);
        clock.set(TimeUnit.SECONDS.toNanos(10));
        assertThat(filter.reserve("overflow", "owner")).isZero();
    }

    /** 构造来自固定网络来源的登录表单。 */
    private MockHttpServletResponse login(LoginRateLimitFilter filter, String peer, String username, String forwarded)
            throws Exception {
        var request = new MockHttpServletRequest("POST", "/login");
        request.setServletPath("/login");
        request.setRemoteAddr(peer);
        request.setParameter("username", username);
        if (forwarded != null) request.addHeader("X-PaperTrace-Login-Source", forwarded);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }
}
