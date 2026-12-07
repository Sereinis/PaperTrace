package com.papertrace.business.config;

import com.papertrace.business.storage.PostgresAdminStore;
import com.papertrace.business.storage.PostgresAdminStore.Account;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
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
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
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
            ObjectProvider<PostgresAdminStore> adminStores,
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
        http.authenticationProvider(adminProvider(username, password, adminStores.getIfAvailable()))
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

    /** 数据库模式从持久化账号认证，本地模式使用内存账号。 */
    private DaoAuthenticationProvider adminProvider(String username, String password, PostgresAdminStore store) {
        var encoder = new BCryptPasswordEncoder();
        UserDetailsService users;
        if (store == null) {
            users = new InMemoryUserDetailsManager(adminUser(configuredAdmin(username, password, encoder)));
        } else {
            if (store.find().isEmpty()) store.initialize(configuredAdmin(username, password, encoder));
            users = name -> store.find().filter(account -> account.username().equals(name))
                    .map(this::adminUser).orElseThrow(() -> new UsernameNotFoundException("管理员不存在"));
        }
        var provider = new DaoAuthenticationProvider(users);
        provider.setPasswordEncoder(encoder);
        return provider;
    }

    /** 校验初始凭据并为账号生成 BCrypt 散列。 */
    private Account configuredAdmin(String username, String password, BCryptPasswordEncoder encoder) {
        if (!username.matches("[A-Za-z0-9_.-]{1,64}")) {
            throw new IllegalStateException("管理员用户名须为 1 至 64 个字母、数字、点、下划线或连字符");
        }
        if (password.isBlank() || password.length() < 16 || password.indexOf('\0') >= 0
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalStateException("启用登录需要设置至少 16 个字符、最多 72 个 UTF-8 字节的管理员密码");
        }
        return new Account(username, encoder.encode(password));
    }

    /** 将持久化账号转换为 Spring Security 使用的用户对象。 */
    private UserDetails adminUser(Account account) {
        return User.withUsername(account.username()).password(account.passwordHash()).roles("ADMIN").build();
    }
}
