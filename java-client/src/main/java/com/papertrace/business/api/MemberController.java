package com.papertrace.business.api;

import com.papertrace.business.config.AccountCredentials;
import com.papertrace.business.storage.PostgresAdminStore;
import com.papertrace.business.storage.PostgresMemberStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/** 提供管理员创建受邀成员账号的页面。 */
@Controller
@ConditionalOnProperty(name = "papertrace.db.enabled", havingValue = "true")
public class MemberController {
    private final PostgresAdminStore admins;
    private final PostgresMemberStore members;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    /** 使用数据库中的管理员和成员账号。 */
    public MemberController(PostgresAdminStore admins, PostgresMemberStore members) {
        this.admins = admins;
        this.members = members;
    }

    /** 显示创建账号表单。 */
    @GetMapping("/members")
    public String members() { return "members"; }

    /** 校验登录名和密码，并保存新成员的密码散列。 */
    @PostMapping("/members")
    public String create(@RequestParam String username, @RequestParam String password, Model model) {
        if (!AccountCredentials.validUsername(username) || !AccountCredentials.validPassword(password)) {
            model.addAttribute("error", "用户名或密码格式不符合要求。");
            return "members";
        }
        try {
            if (admins.find().orElseThrow().username().equals(username)
                    || !members.create(username, encoder.encode(password))) {
                model.addAttribute("error", "这个用户名已经存在。");
                return "members";
            }
            return "redirect:/members?created";
        } catch (DataAccessException failure) {
            model.addAttribute("error", "暂时无法保存账号，请稍后重试。");
            return "members";
        }
    }
}
