package com.papertrace.business.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 管理受邀成员按天独立计数的计费用途额度。 */
@Service
@ConditionalOnProperty(name = "papertrace.db.enabled", havingValue = "true")
public class MemberQuotaService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final Map<Operation, Integer> limits;

    public enum Operation { QUESTION, REPORT, UPLOAD }

    public record Allowance(int limit, int remaining) { }
    public record Quota(Allowance question, Allowance report, Allowance upload, OffsetDateTime resetsAt) { }

    /** 用同一连接池为单个成员串行分配额度。 */
    public MemberQuotaService(JdbcClient jdbc, DataSource dataSource,
                              @Value("${papertrace.quota.questions}") int questions,
                              @Value("${papertrace.quota.reports}") int reports,
                              @Value("${papertrace.quota.uploads}") int uploads) {
        if (questions < 0 || reports < 0 || uploads < 0) throw new IllegalArgumentException("成员每日额度不能为负数");
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(new JdbcTransactionManager(dataSource));
        limits = Map.of(Operation.QUESTION, questions, Operation.REPORT, reports, Operation.UPLOAD, uploads);
    }

    /** 为一项新问答或 PDF 处理登记一次尝试。 */
    public void consume(UUID member, Operation operation) {
        reserve(member, operation, UUID.randomUUID(), null);
    }

    /** 同一天重发相同报告请求时复用其额度，忽略请求专属密钥。 */
    public void consumeReport(UUID member, String requestId, String payload) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
            reserve(member, Operation.REPORT, UUID.fromString(requestId), HexFormat.of().formatHex(digest));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    /** 获取成员本人当前的剩余额度。 */
    public Quota current(UUID member) {
        if (member == null) return null;
        var day = LocalDate.now(ZONE);
        var used = new EnumMap<Operation, Integer>(Operation.class);
        try {
            jdbc.sql("""
                    SELECT operation, count(*) AS used FROM member_quota_use
                    WHERE member_id = ? AND quota_day = ? GROUP BY operation
                    """).param(member).param(day).query((row, index) ->
                    Map.entry(Operation.valueOf(row.getString("operation")), row.getInt("used")))
                    .list().forEach(entry -> used.put(entry.getKey(), entry.getValue()));
        } catch (DataAccessException error) {
            throw new QuotaException("member_quota_unavailable", 503, error);
        }
        return new Quota(allowance(Operation.QUESTION, used), allowance(Operation.REPORT, used),
                allowance(Operation.UPLOAD, used), day.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime());
    }

    /** 成员行锁覆盖检查与登记，事务提交后才允许分派上游任务。 */
    private void reserve(UUID member, Operation operation, UUID requestId, String fingerprint) {
        if (member == null) return;
        try {
            transaction.executeWithoutResult(status -> {
                if (jdbc.sql("SELECT id FROM workbench_member WHERE id = ? FOR UPDATE")
                        .param(member).query(UUID.class).optional().isEmpty()) {
                    throw new QuotaException("member_quota_unavailable", 503, null);
                }
                var day = LocalDate.now(ZONE);
                if (fingerprint != null) {
                    var previous = jdbc.sql("""
                            SELECT report_fingerprint FROM member_quota_use
                            WHERE member_id = ? AND quota_day = ? AND operation = 'REPORT' AND request_id = ?
                            """).param(member).param(day).param(requestId).query(String.class).optional();
                    if (previous.isPresent()) {
                        if (!previous.get().equals(fingerprint)) throw new QuotaException("request_conflict", 409, null);
                        return;
                    }
                }
                long used = jdbc.sql("""
                        SELECT count(*) FROM member_quota_use
                        WHERE member_id = ? AND quota_day = ? AND operation = ?
                        """).param(member).param(day).param(operation.name()).query(Long.class).single();
                if (used >= limits.get(operation)) throw new QuotaException("member_quota_exceeded", 429, null);
                jdbc.sql("""
                        INSERT INTO member_quota_use (member_id, quota_day, operation, request_id, report_fingerprint)
                        VALUES (?, ?, ?, ?, ?)
                        """).param(member).param(day).param(operation.name()).param(requestId).param(fingerprint).update();
            });
        } catch (DataAccessException error) {
            throw new QuotaException("member_quota_unavailable", 503, error);
        }
    }

    /** 配置降低时，剩余次数至少为零。 */
    private Allowance allowance(Operation operation, Map<Operation, Integer> used) {
        int limit = limits.get(operation);
        return new Allowance(limit, Math.max(0, limit - used.getOrDefault(operation, 0)));
    }

    public static final class QuotaException extends RuntimeException {
        private final String code;
        private final int status;

        /** 保留对外错误分类，数据库异常仅供内部定位。 */
        private QuotaException(String code, int status, Throwable cause) {
            super(code, cause);
            this.code = code;
            this.status = status;
        }

        public String code() { return code; }
        public int status() { return status; }
    }
}
