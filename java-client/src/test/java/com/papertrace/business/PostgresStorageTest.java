package com.papertrace.business;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.papertrace.business.api.UploadResponse;
import com.papertrace.business.config.WorkspaceIdentity;
import com.papertrace.business.service.UploadService;
import com.papertrace.business.storage.PostgresAdminStore;
import com.papertrace.business.storage.PostgresUploadStore;
import com.papertrace.internal.PaperTracePythonClient;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** 在隔离 PostgreSQL 上验证迁移、账号认证和上传任务持久化。 */
@EnabledIfEnvironmentVariable(named = "PAPERTRACE_TEST_DB_URL", matches = "jdbc:postgresql://.*")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "papertrace.auth.enabled=true", "papertrace.auth.username=owner",
        "papertrace.auth.password=database-login-fixture-123",
        "papertrace.db.enabled=true", "papertrace.db.username=papertrace_test"
})
class PostgresStorageTest {
    @TempDir static Path appLibrary;
    @LocalServerPort private int port;
    @Autowired private TestRestTemplate rest;
    @Autowired private JdbcClient jdbc;
    @Autowired private PostgresAdminStore admins;
    @Autowired private PostgresUploadStore uploads;
    @MockitoBean private PaperTracePythonClient upstream;

    /** 专用测试变量必须指向隔离数据库，测试论文库由 JUnit 创建。 */
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        properties.add("papertrace.db.url", () -> System.getenv("PAPERTRACE_TEST_DB_URL"));
        properties.add("papertrace.db.password", () -> System.getenv("PAPERTRACE_TEST_DB_PASSWORD"));
        properties.add("papertrace.library-dir", () -> appLibrary.toString());
    }

    /** 创建与登录使用数据库账号，重复初始化保留原散列。 */
    @Test void initializesAndAuthenticatesFromPostgres() throws Exception {
        var stored = admins.find().orElseThrow();
        assertThat(stored.username()).isEqualTo("owner");
        assertThat(new BCryptPasswordEncoder().matches("database-login-fixture-123", stored.passwordHash())).isTrue();
        admins.initialize(new PostgresAdminStore.Account("other", new BCryptPasswordEncoder().encode("other-test-password-123")));
        assertThat(admins.find()).contains(stored);
        assertThat(rest.getForEntity("/api/uploads", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(jdbc.sql("SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank")
                .query(String.class).list()).containsExactly("1", "2");

        var loginUrl = URI.create("http://127.0.0.1:" + port + "/login");
        try (var browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
            var page = browser.send(HttpRequest.newBuilder(loginUrl).build(), HttpResponse.BodyHandlers.ofString());
            var csrf = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(page.body());
            assertThat(csrf.find()).isTrue();
            var form = HttpRequest.newBuilder(loginUrl).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "username=owner&password=database-login-fixture-123&_csrf=" + csrf.group(1))).build();
            assertThat(browser.send(form, HttpResponse.BodyHandlers.discarding()).headers().firstValue("location"))
                    .contains("/");
            var history = HttpRequest.newBuilder(loginUrl.resolve("/api/uploads")).build();
            assertThat(browser.send(history, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
        }
    }

    /** 导入原有任务，提交后落库，并在服务重建时保留最终状态和去重。 */
    @Test void importsLegacyAndPersistsUploadLifecycle(@TempDir Path library) throws Exception {
        var mapper = new ObjectMapper();
        var client = mock(PaperTracePythonClient.class);
        String legacyId = "pdf_" + "1".repeat(64);
        Path metadata = Files.createDirectory(library.resolve(legacyId)).resolve("task.json");
        var legacy = new UploadResponse(legacyId, "legacy.pdf", "processing", null, 0);
        mapper.writeValue(metadata.toFile(), legacy);
        when(client.importDocument(anyString())).thenAnswer(invocation -> """
                {"ok":true,"service_version":"papertrace-internal-question-v1",
                 "document":{"document_id":"%s","chunk_count":2}}
                """.formatted(invocation.getArgument(0).toString()));
        var file = new MockMultipartFile("file", "new.pdf", "application/pdf", "%PDF-test".getBytes());
        UploadResponse ready;
        var service = new UploadService(library.toString(), client, mapper, uploads);
        try {
            assertThat(uploads.find(legacyId).orElseThrow().errorCode()).isEqualTo("interrupted");
            assertThat(mapper.readValue(metadata.toFile(), UploadResponse.class)).isEqualTo(legacy);
            var queued = service.submit(file);
            assertThat(queued.status()).isEqualTo("queued");
            ready = awaitReady(queued.documentId());
            assertThat(library.resolve(ready.documentId()).resolve("source.pdf")).exists();
            assertThat(library.resolve(ready.documentId()).resolve("task.json")).doesNotExist();
        } finally { service.close(); }

        var restarted = new UploadService(library.toString(), client, mapper, uploads);
        try {
            assertThat(restarted.submit(file)).isEqualTo(ready);
            assertThat(restarted.list()).contains(ready);
            verify(client, times(1)).importDocument(ready.documentId());
        } finally { restarted.close(); }
    }

    /** 在短时间内等待模拟导入结束并读取真实数据库状态。 */
    private UploadResponse awaitReady(String id) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var task = uploads.find(id).orElseThrow();
            if (task.status().equals("ready")) return task;
            Thread.sleep(20);
        }
        throw new AssertionError("上传没有进入 ready 状态");
    }

    /** 用真实登录会话验证新成员只得到自己的论文、上传状态和报告。 */
    @Test void isolatesTwoInvitedAccounts() throws Exception {
        String password = "workspace-fixture-password-123";
        try (var admin = browser(); var alice = browser(); var bob = browser()) {
            login(admin, "owner", "database-login-fixture-123");
            var form = get(admin, "/members");
            assertThat(form.statusCode()).isEqualTo(200);
            for (String member : new String[]{"fixture-alice", "fixture-bob"}) {
                var created = post(admin, "/members", "application/x-www-form-urlencoded",
                        encodeForm(Map.of("username", member, "password", password, "_csrf", csrf(form.body()))), null);
                assertThat(created.headers().firstValue("location")).contains("/members?created");
            }
            login(alice, "fixture-alice", password);
            login(bob, "fixture-bob", password);
            assertThat(get(alice, "/members").statusCode()).isEqualTo(403);
            String aliceCsrf = csrf(get(alice, "/").body());
            assertThat(post(alice, "/members", "application/x-www-form-urlencoded",
                    encodeForm(Map.of("username", "fixture-unauthorized", "password", password, "_csrf", aliceCsrf)),
                    null).statusCode()).isEqualTo(403);

            var memberA = memberId("fixture-alice");
            var memberB = memberId("fixture-bob");
            when(upstream.importDocument(anyString())).thenAnswer(invocation -> """
                    {"ok":true,"service_version":"papertrace-internal-question-v1",
                     "document":{"document_id":"%s","chunk_count":1}}
                    """.formatted(invocation.getArgument(0).toString()));
            String multipart = """
                    --workspace-test
                    Content-Disposition: form-data; name="file"; filename="paper.pdf"
                    Content-Type: application/pdf

                    %PDF-member-fixture
                    --workspace-test--
                    """.replace("\n", "\r\n");
            var uploaded = post(alice, "/api/uploads", "multipart/form-data; boundary=workspace-test", multipart, aliceCsrf);
            assertThat(uploaded.statusCode()).isEqualTo(202);
            var mapper = new ObjectMapper();
            String idA = mapper.readTree(uploaded.body()).path("documentId").asText();
            assertThat(idA).endsWith(WorkspaceIdentity.suffix(memberA));
            awaitReady(idA);
            String idB = idA.substring(0, 68) + WorkspaceIdentity.suffix(memberB);
            assertThat(get(alice, "/api/uploads").body()).contains(idA);
            assertThat(get(bob, "/api/uploads").body()).isEqualTo("[]");
            assertThat(get(admin, "/api/uploads").body()).doesNotContain(idA);
            String bobCsrf = csrf(get(bob, "/").body());
            var bobUpload = post(bob, "/api/uploads", "multipart/form-data; boundary=workspace-test", multipart, bobCsrf);
            assertThat(bobUpload.statusCode()).isEqualTo(202);
            assertThat(mapper.readTree(bobUpload.body()).path("documentId").asText()).isEqualTo(idB);
            awaitReady(idB);
            assertThat(get(alice, "/api/uploads").body()).contains(idA).doesNotContain(idB);
            assertThat(get(bob, "/api/uploads").body()).contains(idB).doesNotContain(idA);

            String unscoped = "legacy-paper";
            when(upstream.documents()).thenReturn(catalog(unscoped));
            when(upstream.documents(memberA)).thenReturn(catalog(idA, idB, unscoped));
            when(upstream.documents(memberB)).thenReturn(catalog(idB));
            assertThat(get(alice, "/api/documents").body()).contains(idA).doesNotContain(idB, unscoped);
            assertThat(get(bob, "/api/documents").body()).contains(idB).doesNotContain(idA);
            assertThat(get(admin, "/api/documents").body()).contains(unscoped).doesNotContain(idA, idB);

            var question = post(alice, "/api/questions", "application/json",
                    mapper.writeValueAsString(Map.of("query", "test", "documentId", idB)), aliceCsrf);
            assertThat(question.statusCode()).isEqualTo(404);
            assertThat(question.body()).contains("document_not_found");
            String reportId = UUID.randomUUID().toString();
            String reportBody = """
                    {"requestId":"%s","documentId":"%s","experimentScope":"offline fixture",
                     "resultTarget":{"model":"M","task":"T","dataset":"D","split":"test",
                                     "modelType":"single","requiredConditions":[]}}
                    """.formatted(reportId, idB);
            assertThat(post(alice, "/api/reports", "application/json", reportBody, aliceCsrf).statusCode())
                    .isEqualTo(404);
            verify(upstream, never()).ask(anyString(), anyString(), any(), any());
            verify(upstream, never()).reports(anyString(), any(), any());

            when(upstream.reports(isNull(), isNull(), eq(memberA))).thenReturn(reportHistory(reportId, idA));
            when(upstream.reports(isNull(), isNull(), eq(memberB))).thenReturn(reportHistory(reportId, idB));
            assertThat(get(alice, "/api/reports").body()).contains(idA).doesNotContain(idB);
            assertThat(get(bob, "/api/reports").body()).contains(idB).doesNotContain(idA);
            when(upstream.reports(isNull(), isNull(), eq(memberA))).thenReturn(reportHistory(reportId, idB));
            var invalidHistory = get(alice, "/api/reports");
            assertThat(invalidHistory.statusCode()).isEqualTo(502);
            assertThat(invalidHistory.body()).doesNotContain(idB);
        }
    }

    /** 从已创建成员读取内部身份。 */
    private UUID memberId(String name) {
        return jdbc.sql("SELECT id FROM workbench_member WHERE username = ?").param(name).query(UUID.class).single();
    }

    /** 构造不含论文正文的可控上游目录。 */
    private String catalog(String... ids) throws Exception {
        var root = new ObjectMapper().createObjectNode().put("ok", true)
                .put("service_version", "papertrace-internal-question-v1");
        var items = root.putArray("documents");
        for (String id : ids) items.addObject().put("document_id", id).put("chunk_count", 1);
        return root.toString();
    }

    /** 构造带论文身份的固定报告历史。 */
    private String reportHistory(String id, String document) {
        return """
                {"ok":true,"service_version":"papertrace-internal-question-v1","tasks":[{
                "request":{"request_id":"%s","document_id":"%s","experiment_scope":"offline fixture"},
                "status":"failed","error_code":"interrupted","completed_fields":0,"current_field":null,
                "generation":null,"result":null}]}
                """.formatted(id, document);
    }

    /** 创建独立的会话存储。 */
    private HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    }

    /** 用受保护的登录表单建立会话。 */
    private void login(HttpClient client, String username, String password) throws Exception {
        var form = get(client, "/login");
        String body = encodeForm(Map.of("username", username, "password", password, "_csrf", csrf(form.body())));
        assertThat(post(client, "/login", "application/x-www-form-urlencoded", body, null)
                .headers().firstValue("location")).contains("/");
    }

    /** 只从服务器页面提取请求令牌。 */
    private String csrf(String html) {
        var match = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(html);
        assertThat(match.find()).isTrue();
        return match.group(1);
    }

    /** 对表单编码，并保留证件中出现的特殊字符。 */
    private String encodeForm(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(field -> field.getKey() + "=" + URLEncoder.encode(field.getValue(), StandardCharsets.UTF_8))
                .collect(java.util.stream.Collectors.joining("&"));
    }

    /** 使用对应账号请求业务入口。 */
    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** 通过正常的 HTTP 提交路径验证角色和会话边界。 */
    private HttpResponse<String> post(HttpClient client, String path, String type, String body, String csrf)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", type).POST(HttpRequest.BodyPublishers.ofString(body));
        if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
