package com.papertrace.business.storage;

import com.papertrace.business.api.UploadResponse;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/** 持久化上传任务的公开状态和论文身份。 */
@Repository
@ConditionalOnProperty(name = "papertrace.db.enabled", havingValue = "true")
public class PostgresUploadStore {
    private static final String SELECT = "SELECT document_id, file_name, status, error_code, chunk_count FROM upload_task";
    private static final String INSERT = """
            INSERT INTO upload_task (document_id, file_name, status, error_code, chunk_count, member_id)
            VALUES (?, ?, ?, ?, ?, ?::uuid)
            """;
    private static final RowMapper<UploadResponse> TASK = (row, index) -> new UploadResponse(
            row.getString("document_id"), row.getString("file_name"), row.getString("status"),
            row.getString("error_code"), row.getLong("chunk_count"));
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    /** 使用同一连接池访问任务并执行历史导入事务。 */
    public PostgresUploadStore(JdbcClient jdbc, DataSource dataSource) {
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(new JdbcTransactionManager(dataSource));
    }

    /** 导入旧任务并标记上次执行中断，已有数据库记录优先。 */
    public void restore(List<UploadResponse> legacyTasks) {
        transaction.executeWithoutResult(status -> {
            for (UploadResponse task : legacyTasks) {
                insert(INSERT + "ON CONFLICT (document_id) DO NOTHING", task, null);
            }
            jdbc.sql("""
                    UPDATE upload_task SET status = 'failed', error_code = 'interrupted', chunk_count = 0
                    WHERE status IN ('queued', 'processing')
                    """).update();
        });
    }

    /** 返回按论文身份排序的任务。 */
    public List<UploadResponse> list() {
        return list(null);
    }

    /** 只读取当前工作台的任务。 */
    public List<UploadResponse> list(UUID member) {
        return jdbc.sql(SELECT + " WHERE member_id IS NOT DISTINCT FROM ?::uuid ORDER BY document_id")
                .param(member).query(TASK).list();
    }

    /** 按论文身份查找任务，用于重复上传和状态更新。 */
    public Optional<UploadResponse> find(String id) {
        return jdbc.sql(SELECT + " WHERE document_id = ?").param(id).query(TASK).optional();
    }

    /** 登记新任务，为后续保存和处理保留论文身份。 */
    public void create(UploadResponse task, UUID member) { insert(INSERT, task, member); }

    /** 只更新既有任务的状态。 */
    public void update(UploadResponse task) {
        int changed = jdbc.sql("UPDATE upload_task SET status = ?, error_code = ?, chunk_count = ? WHERE document_id = ?")
                .param(task.status()).param(task.errorCode()).param(task.chunkCount()).param(task.documentId()).update();
        if (changed != 1) throw new IllegalStateException("数据库上传任务不存在");
    }

    /** 使用参数绑定写入上传任务。 */
    private void insert(String sql, UploadResponse task, UUID member) {
        jdbc.sql(sql).param(task.documentId()).param(task.fileName()).param(task.status())
                .param(task.errorCode()).param(task.chunkCount()).param(member).update();
    }
}
