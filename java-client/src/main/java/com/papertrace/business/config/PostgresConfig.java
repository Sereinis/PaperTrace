package com.papertrace.business.config;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 在数据库模式中连接 PostgreSQL，并在业务读写之前运行版本化迁移。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "papertrace.db.enabled", havingValue = "true")
public class PostgresConfig {
    /** 创建只在数据库模式中使用的连接池。 */
    @Bean(destroyMethod = "close")
    HikariDataSource postgresDataSource(
            @Value("${papertrace.auth.enabled}") boolean authEnabled,
            @Value("${papertrace.db.url}") String url,
            @Value("${papertrace.db.username}") String user,
            @Value("${papertrace.db.password}") String password) {
        if (!authEnabled) throw new IllegalStateException("数据库模式需要启用私有登录");
        if (!url.startsWith("jdbc:postgresql://") || user.isBlank() || password.isBlank()) {
            throw new IllegalStateException("请配置 PostgreSQL JDBC 地址、用户名和密码");
        }
        var dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(url);
        dataSource.setUsername(user);
        dataSource.setPassword(password);
        dataSource.setMaximumPoolSize(4);
        dataSource.setConnectionTimeout(5_000);
        return dataSource;
    }

    /** 完成或验证 Flyway 迁移后提供 JDBC 访问对象。 */
    @Bean
    JdbcClient postgresJdbc(HikariDataSource dataSource) {
        Flyway.configure().dataSource(dataSource).cleanDisabled(true).load().migrate();
        return JdbcClient.create(dataSource);
    }
}
