package com.papertrace.business;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.papertrace.business.api.UploadResponse;
import com.papertrace.business.service.UploadService;
import com.papertrace.business.storage.PostgresAdminStore;
import com.papertrace.business.storage.PostgresUploadStore;
import com.papertrace.internal.PaperTracePythonClient;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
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
        assertThat(jdbc.sql("SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL")
                .query(String.class).list()).containsExactly("1");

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
}
