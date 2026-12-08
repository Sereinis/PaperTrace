package com.papertrace.business.config;

import java.nio.charset.StandardCharsets;

/** 管理员和受邀成员采用相同的登录凭据约束。 */
public final class AccountCredentials {
    private AccountCredentials() { }

    /** 登录名仅接受有限长度的 ASCII 标识。 */
    public static boolean validUsername(String username) {
        return username != null && username.matches("[A-Za-z0-9_.-]{1,64}");
    }

    /** BCrypt 密码最长为 72 个 UTF-8 字节。 */
    public static boolean validPassword(String password) {
        return password != null && !password.isBlank() && password.length() >= 16
                && password.indexOf('\0') < 0 && password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }
}
