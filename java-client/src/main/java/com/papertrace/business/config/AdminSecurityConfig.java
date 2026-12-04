package com.papertrace.business.config;

import java.nio.charset.StandardCharsets;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

/** 在私有模式下以单管理员会话保护工作台及其业务接口。 */
@Configuration(proxyBeanMethods = false)
public class AdminSecurityConfig {
    /** 保留本地启动方式，为私有模式校验账户配置并启用表单和 CSRF 防护。 */
    @Bean
    SecurityFilterChain workbenchSecurity(
            HttpSecurity http,
            @Value("${papertrace.auth.enabled}") boolean enabled,
            @Value("${papertrace.auth.username}") String username,
            @Value("${papertrace.auth.password}") String password) throws Exception {
        if (!enabled) {
            return http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                    .csrf(AbstractHttpConfigurer::disable)
                    .logout(AbstractHttpConfigurer::disable)
                    .build();
        }

        var api = PathPatternRequestMatcher.withDefaults().matcher("/api/**");
        var loginPage = new LoginUrlAuthenticationEntryPoint("/login");
        loginPage.setFavorRelativeUris(true);
        http.authenticationProvider(adminProvider(username, password))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/login", "/app.css", "/healthz").permitAll()
                        .requestMatchers(HttpMethod.POST, "/login").permitAll()
                        .anyRequest().authenticated())
                .requestCache(AbstractHttpConfigurer::disable)
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, failure) -> {
                            if (api.matches(request)) response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            else loginPage.commence(request, response, failure);
                        })
                        .accessDeniedHandler((request, response, failure) -> {
                            var user = SecurityContextHolder.getContext().getAuthentication();
                            if (api.matches(request) && (user == null || user instanceof AnonymousAuthenticationToken)) {
                                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            } else {
                                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                            }
                        }))
                .formLogin(form -> form.loginPage("/login").defaultSuccessUrl("/", true))
                .logout(logout -> logout.logoutSuccessUrl("/login?logout").deleteCookies("PAPERTRACE_SESSION"));
        return http.build();
    }

    /** 仅在内存中保留单管理员的 BCrypt 散列，拒绝不符合配置要求的凭据。 */
    private DaoAuthenticationProvider adminProvider(String username, String password) {
        if (!username.matches("[A-Za-z0-9_.-]{1,64}")) {
            throw new IllegalStateException("管理员用户名须为 1 至 64 个字母、数字、点、下划线或连字符");
        }
        if (password.isBlank() || password.length() < 16 || password.indexOf('\0') >= 0
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalStateException("启用登录需要设置至少 16 个字符、最多 72 个 UTF-8 字节的管理员密码");
        }
        var encoder = new BCryptPasswordEncoder();
        var admin = User.withUsername(username).password(encoder.encode(password)).roles("ADMIN").build();
        var provider = new DaoAuthenticationProvider(new InMemoryUserDetailsManager(admin));
        provider.setPasswordEncoder(encoder);
        return provider;
    }
}
