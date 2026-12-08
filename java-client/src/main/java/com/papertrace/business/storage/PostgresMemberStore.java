package com.papertrace.business.storage;

import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 保存受邀成员的身份和登录散列。 */
@Repository
@ConditionalOnProperty(name = "papertrace.db.enabled", havingValue = "true")
public class PostgresMemberStore {
    private final JdbcClient jdbc;

    /** 使用经过迁移的工作台数据库。 */
    public PostgresMemberStore(JdbcClient jdbc) { this.jdbc = jdbc; }

    /** 按登录名读取已创建的成员。 */
    public Optional<Account> find(String username) {
        return jdbc.sql("SELECT id, username, password_hash FROM workbench_member WHERE username = ?")
                .param(username).query((row, index) -> new Account(row.getObject("id", UUID.class),
                        row.getString("username"), row.getString("password_hash"))).optional();
    }

    /** 并发创建同名成员时只保留首次写入。 */
    public boolean create(String username, String passwordHash) {
        return jdbc.sql("""
                INSERT INTO workbench_member (id, username, password_hash) VALUES (?, ?, ?)
                ON CONFLICT (username) DO NOTHING
                """).params(UUID.randomUUID(), username, passwordHash).update() == 1;
    }

    /** 成员的固定标识、登录名和密码散列。 */
    public record Account(UUID id, String username, String passwordHash) { }
}
