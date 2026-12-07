package com.papertrace.business.storage;

import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 读写单管理员的用户名和密码散列。 */
@Repository
@ConditionalOnProperty(name = "papertrace.db.enabled", havingValue = "true")
public class PostgresAdminStore {
    private final JdbcClient jdbc;

    /** 接收已执行数据库迁移的 JDBC 客户端。 */
    public PostgresAdminStore(JdbcClient jdbc) { this.jdbc = jdbc; }

    /** 读取当前管理员账号。 */
    public Optional<Account> find() {
        return jdbc.sql("SELECT username, password_hash FROM workbench_admin WHERE singleton")
                .query((row, index) -> new Account(row.getString("username"), row.getString("password_hash")))
                .optional();
    }

    /** 仅在空库初始化管理员，保留已有账号。 */
    public Account initialize(Account account) {
        jdbc.sql("""
                INSERT INTO workbench_admin (username, password_hash) VALUES (?, ?)
                ON CONFLICT (singleton) DO NOTHING
                """).params(account.username(), account.passwordHash()).update();
        return find().orElseThrow();
    }

    /** 数据库存储的管理员信息。 */
    public record Account(String username, String passwordHash) { }
}
