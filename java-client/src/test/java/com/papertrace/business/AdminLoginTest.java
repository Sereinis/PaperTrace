package com.papertrace.business;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.papertrace.business.api.DocumentResponse;
import com.papertrace.business.api.UploadResponse;
import com.papertrace.business.service.DocumentApplicationService;
import com.papertrace.business.service.QuestionApplicationService;
import com.papertrace.business.service.ReportApplicationService;
import com.papertrace.business.service.UploadService;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** 通过真实 HTTP 会话验证登录链路，业务服务使用离线替身。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "papertrace.auth.enabled=true", "papertrace.auth.username=owner",
        "papertrace.auth.password=login-test-fixture-123", "server.servlet.session.cookie.secure=false"
})
class AdminLoginTest {
    private static final String REPORT = """
            {"requestId":"12345678-1234-4234-8234-123456789abc","documentId":"paper-a", "experimentScope":"Alpha on X",
              "resultTarget":{"model":"Alpha","task":"classification","dataset":"X","split":"test",
                              "modelType":"single","requiredConditions":[]}}
            """;
    private final CookieManager cookies = new CookieManager();
    private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
    @LocalServerPort private int port;
    @MockitoBean private DocumentApplicationService documents;
    @MockitoBean private QuestionApplicationService questions;
    @MockitoBean private ReportApplicationService reports;
    @MockitoBean private UploadService uploads;

    /** 匿名请求不能读取工作台和历史，也不会进入提交服务。 */
    @Test void anonymousRequestsStopAtLogin() throws Exception {
        for (String page : List.of("/", "/index.html", "/app.js")) {
            var response = get(page);
            assertThat(response.statusCode()).isEqualTo(302);
            assertThat(response.headers().firstValue("location")).contains("/login");
        }
        for (String path : List.of("/api/documents", "/api/reports", "/api/uploads")) {
            assertThat(get(path).statusCode()).isEqualTo(401);
        }
        for (String path : List.of("/api/questions", "/api/reports", "/api/uploads")) {
            assertThat(post(path, "application/json", "{}", null).statusCode()).isEqualTo(401);
        }
        assertThat(get("/healthz").body()).isEqualTo("ok");
        verifyNoInteractions(documents, questions, reports, uploads);
    }

    /** 在有效会话下使用页面令牌访问所有读写入口，并确认退出使旧会话失效。 */
    @Test void formLoginProtectedActionsAndLogout() throws Exception {
        when(documents.list()).thenReturn(new DocumentResponse(List.of(new DocumentResponse.Document("paper-a", 1))));
        when(uploads.submit(any())).thenReturn(new UploadResponse("paper-a", "paper.pdf", "queued", null, 0));
        String loginToken = token(get("/login").body(), "name=\"_csrf\" value=\"([^\"]+)\"");
        String anonymousSession = sessionId();
        String form = "application/x-www-form-urlencoded";
        assertThat(post("/login", form, "username=owner&password=incorrect", null).statusCode()).isEqualTo(403);
        assertThat(post("/login", form, "username=owner&password=incorrect&_csrf=" + loginToken, null)
                .headers().firstValue("location")).contains("/login?error");
        assertThat(get("/login?error").body()).contains("用户名或密码不正确");
        loginToken = token(get("/login").body(), "name=\"_csrf\" value=\"([^\"]+)\"");
        var signedIn = post("/login", form, "username=owner&password=login-test-fixture-123&_csrf=" + loginToken, null);
        assertThat(signedIn.headers().firstValue("location")).contains("/");
        assertThat(signedIn.headers().allValues("set-cookie")).anySatisfy(cookie ->
                assertThat(cookie).contains("PAPERTRACE_SESSION=", "HttpOnly", "SameSite=Lax"));
        assertThat(sessionId()).isNotEqualTo(anonymousSession);

        var page = get("/");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.headers().firstValue("cache-control")).hasValueSatisfying(value -> assertThat(value).contains("no-store"));
        assertThat(page.body()).contains("退出登录", "report-export", "generation-key");
        String csrf = token(page.body(), "name=\"csrf-token\" content=\"([^\"]+)\"");
        assertThat(get("/api/documents").body()).contains("paper-a");
        assertThat(get("/api/reports").statusCode()).isEqualTo(200);
        assertThat(get("/api/uploads").statusCode()).isEqualTo(200);
        String question = "{\"query\":\"q\",\"documentId\":\"paper-a\"}";
        assertThat(post("/api/questions", "application/json", question, null).statusCode()).isEqualTo(403);
        verifyNoInteractions(questions);
        assertThat(post("/api/questions", "application/json", question, csrf).statusCode()).isEqualTo(200);
        verify(questions).ask("q", "paper-a", "deepseek-test-fixture");
        assertThat(post("/api/reports", "application/json", REPORT, csrf).statusCode()).isEqualTo(202);
        verify(reports).submit(any(), eq("deepseek-test-fixture"));
        String upload = "--papertrace-test\r\nContent-Disposition: form-data; name=\"file\"; filename=\"paper.pdf\"\r\n"
                + "Content-Type: application/pdf\r\n\r\n%PDF-1.7\r\n--papertrace-test--\r\n";
        assertThat(post("/api/uploads", "multipart/form-data; boundary=papertrace-test", upload, csrf).statusCode()).isEqualTo(202);
        verify(uploads).submit(argThat(file -> "paper.pdf".equals(file.getOriginalFilename())));

        assertThat(post("/logout", form, "", null).statusCode()).isEqualTo(403);
        String signedInSession = sessionId();
        String logoutToken = token(page.body(), "name=\"_csrf\" value=\"([^\"]+)\"");
        assertThat(post("/logout", form, "_csrf=" + logoutToken, null).headers().firstValue("location"))
                .contains("/login?logout");
        var oldCookie = HttpRequest.newBuilder(uri("/api/documents"))
                .header("Cookie", "PAPERTRACE_SESSION=" + signedInSession).build();
        try (var freshClient = HttpClient.newHttpClient()) {
            assertThat(freshClient.send(oldCookie, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
        }
    }

    /** 提取当前浏览器会话标识，用于验证登录换号与退出失效。 */
    private String sessionId() {
        return cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals("PAPERTRACE_SESSION"))
                .findFirst().orElseThrow().getValue();
    }

    /** 从实际渲染的表单或页面元数据读取令牌。 */
    private String token(String html, String pattern) {
        var match = Pattern.compile(pattern).matcher(html);
        assertThat(match.find()).isTrue();
        return match.group(1);
    }

    /** 生成本测试实例的回环 URL。 */
    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + path); }

    /** 通过当前浏览器会话读取同源资源。 */
    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** 使用登录会话发送表单、JSON 或文件，生成认证使用固定测试数据。 */
    private HttpResponse<String> post(String path, String contentType, String body, String csrf) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
        if (path.equals("/api/questions") || path.equals("/api/reports")) {
            request.header("X-DeepSeek-Api-Key", "deepseek-test-fixture");
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
