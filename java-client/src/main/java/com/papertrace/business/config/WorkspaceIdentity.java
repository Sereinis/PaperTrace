package com.papertrace.business.config;

import com.papertrace.business.storage.PostgresMemberStore.Account;
import java.util.UUID;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.authority.AuthorityUtils;

/** 从已认证的 Spring Security 会话取得成员身份。 */
public final class WorkspaceIdentity {
    private WorkspaceIdentity() { }

    /** 管理员和单用户模式沿用原存储空间。 */
    public static UUID memberId() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getPrincipal() instanceof Member member ? member.id : null;
    }

    /** 返回成员文件身份后缀，由服务端根据会话标识派生。 */
    public static String suffix(UUID member) { return "_" + member.toString().replace("-", ""); }

    /** 判断文档属于当前工作台，兼容管理员的原有文档。 */
    public static boolean canReadDocument(String documentId, UUID member) {
        if (member != null) {
            return documentId.matches("pdf_[0-9a-f]{64}" + suffix(member));
        }
        return !documentId.matches("pdf_[0-9a-f]{64}_[0-9a-f]{32}");
    }

    /** 持有不可由请求参数替换的成员标识。 */
    public static final class Member extends User {
        private final UUID id;

        /** 由数据库的认证结果创建成员会话。 */
        public Member(Account account) {
            super(account.username(), account.passwordHash(), AuthorityUtils.createAuthorityList("ROLE_MEMBER"));
            id = account.id();
        }
    }
}
