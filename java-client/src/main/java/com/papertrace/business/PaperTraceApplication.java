package com.papertrace.business;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;

/** PaperTrace Java 业务后端启动入口。 */
@SpringBootApplication(exclude = {UserDetailsServiceAutoConfiguration.class,
        DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
public class PaperTraceApplication {
    /** 启动 Spring Boot 应用。 */
    public static void main(String[] args) {
        SpringApplication.run(PaperTraceApplication.class, args);
    }
}
