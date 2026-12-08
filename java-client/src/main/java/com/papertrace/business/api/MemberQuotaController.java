package com.papertrace.business.api;

import com.papertrace.business.config.WorkspaceIdentity;
import com.papertrace.business.service.MemberQuotaService;
import com.papertrace.business.service.MemberQuotaService.Quota;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 只公布当前会话所属成员的每日额度。 */
@RestController
@ConditionalOnProperty(name = "papertrace.db.enabled", havingValue = "true")
public class MemberQuotaController {
    private final MemberQuotaService quota;

    public MemberQuotaController(MemberQuotaService quota) { this.quota = quota; }

    /** 管理员没有成员配额。 */
    @GetMapping("/api/member-quota")
    public ResponseEntity<Quota> current() {
        var remaining = quota.current(WorkspaceIdentity.memberId());
        if (remaining == null) return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(remaining);
    }
}
