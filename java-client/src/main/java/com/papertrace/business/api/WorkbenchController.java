package com.papertrace.business.api;

import com.papertrace.business.config.WorkspaceIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/** 渲染工作台和管理员登录页，并提供独立的 Java 探活端点。 */
@Controller
public class WorkbenchController {
    private final boolean authEnabled;
    private final boolean databaseEnabled;

    /** 读取工作台登录模式。 */
    public WorkbenchController(@Value("${papertrace.auth.enabled}") boolean authEnabled,
                               @Value("${papertrace.db.enabled}") boolean databaseEnabled) {
        this.authEnabled = authEnabled;
        this.databaseEnabled = databaseEnabled;
    }

    /** 私有模式下，页面中的表单和脚本使用当前会话的 CSRF 令牌。 */
    @GetMapping({"/", "/index.html"})
    public String index(Model model, HttpServletRequest request) {
        model.addAttribute("authEnabled", authEnabled);
        model.addAttribute("canManageMembers", databaseEnabled && request.isUserInRole("ADMIN"));
        model.addAttribute("hasMemberQuota", databaseEnabled && WorkspaceIdentity.memberId() != null);
        return "index";
    }

    /** 显示私有工作台的登录表单。 */
    @GetMapping("/login")
    public String login() { return authEnabled ? "login" : "redirect:/"; }

    /** 只报告 Java 服务是否正在响应，不访问论文库或上游服务。 */
    @GetMapping("/healthz")
    @ResponseBody
    public String health() { return "ok"; }
}
