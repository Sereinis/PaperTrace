package com.papertrace.business.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.papertrace.business.api.UploadResponse;
import com.papertrace.business.config.WorkspaceIdentity;
import com.papertrace.business.storage.PostgresUploadStore;
import com.papertrace.internal.PaperTracePythonClient;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/** 上传任务按工作台持久化，保存成功后执行一次导入。 */
@Service
public class UploadService {
    private final Path root;
    private final PaperTracePythonClient client;
    private final ObjectMapper mapper;
    private final PostgresUploadStore database;
    private final MemberQuotaService quota;
    private final Map<String, UploadResponse> tasks = new TreeMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private boolean active;

    /** 初始化原有文件存储。 */
    public UploadService(String directory, PaperTracePythonClient client, ObjectMapper mapper) throws IOException {
        this(directory, client, mapper, null);
    }

    /** 加载历史状态，数据库模式下保留旧元数据文件并导入其任务。 */
    public UploadService(String directory, PaperTracePythonClient client, ObjectMapper mapper,
                         @Nullable PostgresUploadStore database) throws IOException {
        this(directory, client, mapper, database, null);
    }

    /** 接入数据库模式的成员额度并恢复原有上传记录。 */
    @Autowired
    public UploadService(@Value("${papertrace.library-dir:}") String directory, PaperTracePythonClient client,
                         ObjectMapper mapper, @Nullable PostgresUploadStore database,
                         @Nullable MemberQuotaService quota) throws IOException {
        this.client = client;
        this.mapper = mapper;
        this.database = database;
        this.quota = quota;
        if (database != null && directory.isBlank()) throw new IllegalStateException("数据库模式需要配置论文库目录");
        if (directory.isBlank()) { root = null; return; }
        Path configured = Path.of(directory);
        if (!configured.isAbsolute()) throw new IllegalArgumentException("论文库必须为绝对路径");
        Files.createDirectories(configured);
        root = configured.toRealPath();
        var legacyTasks = new ArrayList<UploadResponse>();
        try (var folders = Files.newDirectoryStream(root, "pdf_*")) {
            for (Path folder : folders) {
                String id = folder.getFileName().toString();
                if (!id.matches("pdf_[0-9a-f]{64}(_[0-9a-f]{32})?") || Files.isSymbolicLink(folder)
                        || !folder.toRealPath().getParent().equals(root))
                    throw new IOException("论文库身份无效");
                if (id.length() == 101) continue;
                Path metadata = folder.resolve("task.json");
                if (!Files.exists(metadata)) continue;
                if (Files.isSymbolicLink(metadata)) throw new IOException("任务不可为符号链接");
                UploadResponse task = mapper.readValue(metadata.toFile(), UploadResponse.class);
                if (!folder.getFileName().toString().equals(task.documentId())
                        || !Set.of("queued", "processing", "ready", "failed").contains(task.status()))
                    throw new IOException("任务元数据无效");
                if (database != null) {
                    legacyTasks.add(task);
                    continue;
                }
                if (Set.of("queued", "processing").contains(task.status())) {
                    task = new UploadResponse(task.documentId(), task.fileName(), "failed", "interrupted", 0);
                    persist(task);
                }
                tasks.put(task.documentId(), task);
            }
        }
        if (database != null) database.restore(legacyTasks);
    }

    /** 返回安全状态副本，任务失败不隐藏，未启用时返回空列表。 */
    public synchronized List<UploadResponse> list() {
        if (database == null) return List.copyOf(tasks.values());
        try { return database.list(WorkspaceIdentity.memberId()); }
        catch (DataAccessException error) { throw new UploadException("upload_storage_failed", 503); }
    }

    /** 校验扩展名、字节和PDF签名，以内容哈希寻址，重复上传复用状态。 */
    public synchronized UploadResponse submit(MultipartFile file) {
        if (root == null) throw new UploadException("uploads_disabled", 503);
        String name = file.getOriginalFilename();
        if (name == null || name.length() > 180 || name.chars().anyMatch(c -> c < 32)
                || !name.toLowerCase(Locale.ROOT).endsWith(".pdf") || file.isEmpty()
                || file.getSize() > 10 * 1024 * 1024) throw new UploadException("invalid_upload", 400);
        // 文件名仅展示，剥离目录部分，不作为任何落盘路径。
        name = name.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        try {
            byte[] bytes;
            try (var input = file.getInputStream()) { bytes = input.readNBytes(10 * 1024 * 1024 + 1); }
            if (bytes.length < 5 || bytes.length > 10 * 1024 * 1024
                    || !new String(bytes, 0, 5, java.nio.charset.StandardCharsets.US_ASCII).equals("%PDF-"))
                throw new UploadException("invalid_upload", 400);
            var member = WorkspaceIdentity.memberId();
            String id = "pdf_" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
                    + (member == null ? "" : WorkspaceIdentity.suffix(member));
            var existing = find(id);
            if (existing.isPresent()) return existing.get();
            if (active) throw new UploadException("import_busy", 409);
            Path folder = root.resolve(id);
            if (Files.exists(folder)) throw new UploadException("upload_conflict", 409);
            if (quota != null) quota.consume(member, MemberQuotaService.Operation.UPLOAD);
            var task = new UploadResponse(id, name, "queued", null, 0);
            register(task, folder, bytes, member);
            active = true;
            executor.submit(() -> process(id));
            return task;
        } catch (UploadException | MemberQuotaService.QuotaException error) { throw error;
        } catch (DataAccessException error) { throw new UploadException("upload_storage_failed", 503);
        } catch (Exception error) { throw new UploadException("upload_storage_failed", 500); }
    }

    /** 先登记数据库任务，确保保存中断时能恢复状态且不执行导入。 */
    private void register(UploadResponse task, Path folder, byte[] bytes, UUID member) throws IOException {
        if (database != null) database.create(task, member);
        try {
            Files.createDirectory(folder);
            atomic(folder.resolve("source.pdf"), bytes);
        } catch (IOException error) {
            if (database != null) update(task.documentId(), "failed", "upload_storage_failed", 0);
            throw error;
        }
        if (database == null) {
            persist(task);
            tasks.put(task.documentId(), task);
        }
    }

    /** 后台仅请求一次Python导入；超时或失败保留状态，不续跑。 */
    private void process(String id) {
        try {
            update(id, "processing", null, 0);
            var response = mapper.readTree(client.importDocument(id));
            var document = response.path("document");
            if (!response.path("ok").isBoolean() || !response.path("ok").booleanValue()
                    || !response.path("service_version").asText().equals("papertrace-internal-question-v1")
                    || !document.path("document_id").asText().equals(id)
                    || !document.path("chunk_count").isIntegralNumber()
                    || !document.path("chunk_count").canConvertToLong() || document.path("chunk_count").asLong() < 1
                    || document.path("chunk_count").asLong() > 300)
                throw new IOException("导入响应无效");
            update(id, "ready", null, document.path("chunk_count").asLong());
        } catch (Exception error) {
            String code = "import_failed";
            if (error instanceof java.net.http.HttpTimeoutException) code = "import_timeout";
            if (error instanceof InterruptedException) { Thread.currentThread().interrupt(); code = "interrupted"; }
            if (error instanceof PaperTracePythonClient.PythonResponseException upstream) {
                try {
                    var envelope = mapper.readTree(upstream.body());
                    String candidate = envelope.path("error").path("code").asText();
                    if (upstream.status() == 422 && envelope.path("ok").isBoolean() && !envelope.path("ok").booleanValue()
                            && envelope.path("error").path("service_version").asText().equals("papertrace-internal-question-v1")
                            && Set.of("encrypted_pdf", "page_limit", "text_limit", "chunk_limit", "no_extractable_text",
                               "pdf_parse_failed", "import_already_attempted", "invalid_upload", "uploads_disabled", "import_busy").contains(candidate))
                        code = candidate;
                } catch (Exception ignored) { /* 未知正文不对外暴露。 */ }
            }
            try { update(id, "failed", code, 0); }
            catch (IOException | DataAccessException ignored) { /* 下次启动恢复中断状态。 */ }
        } finally { synchronized (this) { active = false; } }
    }

    /** 从当前存储查找任务。 */
    private Optional<UploadResponse> find(String id) {
        return database == null ? Optional.ofNullable(tasks.get(id)) : database.find(id);
    }

    /** 在当前存储中保留任务文件名并更新处理状态。 */
    private synchronized void update(String id, String status, String code, long count) throws IOException {
        var task = new UploadResponse(id, find(id).orElseThrow().fileName(), status, code, count);
        if (database != null) { database.update(task); return; }
        tasks.put(id, task);
        persist(task);
    }

    /** 用固定元数据文件名原子保存任务状态。 */
    private void persist(UploadResponse task) throws IOException {
        atomic(root.resolve(task.documentId()).resolve("task.json"), mapper.writeValueAsBytes(task));
    }

    /** 同目录临时文件原子替换，不采用原始文件名。 */
    private static void atomic(Path target, byte[] bytes) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".upload-", ".tmp");
        try {
            Files.write(temporary, bytes);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    /** 关闭自身执行器，不等待或自动恢复计费任务。 */
    @PreDestroy
    public void close() { executor.shutdownNow(); }

    /** 固定安全上传错误，不包含原始正文或路径。 */
    public static class UploadException extends RuntimeException {
        public final String code;
        public final int status;
        /** 保存错误分类及HTTP状态。 */
        public UploadException(String code, int status) { super("论文上传未完成"); this.code = code; this.status = status; }
    }
}
