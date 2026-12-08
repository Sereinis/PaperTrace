package com.papertrace.business.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/** 在密码散列校验前限制登录次数，并限制计数所用的内存。 */
final class LoginRateLimitFilter extends OncePerRequestFilter {
    private static final String SOURCE_HEADER = "X-PaperTrace-Login-Source";
    private static final int MAX_SOURCES = 4096;
    private final PathPatternRequestMatcher login = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, "/login");
    private final Map<String, Window> sources = new HashMap<>();
    private final String proxyHost;
    private final int accountLimit;
    private final int sourceLimit;
    private final long windowNanos;
    private final LongSupplier clock;

    /** 使用单调时钟计算等待时间。 */
    LoginRateLimitFilter(String proxyHost, int accountLimit, int sourceLimit, int windowSeconds, LongSupplier clock) {
        if (accountLimit < 1 || sourceLimit < accountLimit || sourceLimit > 1000
                || windowSeconds < 1 || windowSeconds > 3600) {
            throw new IllegalArgumentException("登录限流参数无效");
        }
        this.proxyHost = proxyHost;
        this.accountLimit = accountLimit;
        this.sourceLimit = sourceLimit;
        this.windowNanos = TimeUnit.SECONDS.toNanos(windowSeconds);
        this.clock = clock;
    }

    /** 只限制登录表单的 POST 请求。 */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !login.matches(request);
    }

    /** 到达阈值时在认证之前返回 429 和剩余等待时间。 */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String submitted = request.getParameter("username");
        String username = submitted == null ? "" : submitted.trim();
        String account = AccountCredentials.validUsername(username) ? username.toLowerCase(Locale.ROOT) : "";
        long wait = reserve(source(request), account);
        if (wait == 0) {
            chain.doFilter(request, response);
            return;
        }
        response.setHeader("Retry-After", Long.toString(wait));
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType("text/html;charset=UTF-8");
        response.getWriter().write("""
                <!doctype html><html lang="zh-CN"><meta charset="utf-8"><title>请稍后登录</title>
                <p>登录尝试过多，请等待 %d 秒后重试。</p><a href="/login">返回登录页</a></html>
                """.formatted(wait));
    }

    /** 仅接受已配置代理写入的单个合法 IP，直接请求使用连接源地址。 */
    private String source(HttpServletRequest request) {
        String peer = request.getRemoteAddr();
        if (proxyHost.isBlank()) return peer;
        var headers = request.getHeaders(SOURCE_HEADER);
        if (!headers.hasMoreElements()) return peer;
        String forwarded = headers.nextElement();
        if (headers.hasMoreElements() || forwarded.length() > 45
                || !forwarded.matches("(?:[0-9]+(?:\\.[0-9]+){3}|[0-9A-Fa-f.]*:[0-9A-Fa-f:.]+)")) return peer;
        try {
            var peerIp = InetAddress.getByName(peer);
            if (Arrays.asList(InetAddress.getAllByName(proxyHost)).contains(peerIp)) {
                return InetAddress.getByName(forwarded).getHostAddress();
            }
        } catch (UnknownHostException ignored) {
            // 代理无法确认时回退到当前连接。
        }
        return peer;
    }

    /** 同步登记一次完整尝试，避免并发请求透支额度。 */
    synchronized long reserve(String source, String username) {
        long now = clock.getAsLong();
        Window current = sources.get(source);
        if (current == null || now - current.started >= windowNanos) {
            if (current == null && sources.size() >= MAX_SOURCES) {
                sources.values().removeIf(window -> now - window.started >= windowNanos);
                if (sources.size() >= MAX_SOURCES) {
                    long oldest = sources.values().stream().mapToLong(window -> now - window.started).max().orElse(0);
                    return secondsRemaining(oldest);
                }
            }
            current = new Window(now);
            sources.put(source, current);
        }
        int count = current.accounts.getOrDefault(username, 0);
        if (current.attempts >= sourceLimit || count >= accountLimit) {
            return secondsRemaining(now - current.started);
        }
        current.accounts.put(username, count + 1);
        current.attempts++;
        return 0;
    }

    /** 向上取整以便浏览器在等待期结束后重试。 */
    private long secondsRemaining(long elapsed) {
        return TimeUnit.NANOSECONDS.toSeconds(windowNanos - elapsed - 1) + 1;
    }

    private static final class Window {
        private final long started;
        private final Map<String, Integer> accounts = new HashMap<>();
        private int attempts;

        /** 从该来源的首次登录提交开始计时。 */
        private Window(long started) { this.started = started; }
    }
}
