package com.examhelper.web;

import com.examhelper.auth.InviteService;
import com.examhelper.auth.SessionService;
import com.examhelper.billing.QuotaService;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.AuditRow;
import com.examhelper.model.Models.InviteRow;
import com.examhelper.model.Models.UserRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理后台：用户列表/详情、重置用量、设置日预算、停用/启用、发码/停用码、审计查询。
 * 所有写操作落 admin_audit；响应一律不含 password_hash 与会话 ID。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final Db db;
    private final InviteService invites;
    private final CurrentUser currentUser;
    private final ExamHelperProperties props;
    private final QuotaService quotaService;

    public AdminController(Db db, InviteService invites, CurrentUser currentUser,
                           ExamHelperProperties props, QuotaService quotaService) {
        this.db = db;
        this.invites = invites;
        this.currentUser = currentUser;
        this.props = props;
        this.quotaService = quotaService;
    }

    // ---------------- 用户 ----------------

    @GetMapping("/users")
    public Map<String, Object> users(@RequestParam(defaultValue = "1") int page,
                                     @RequestParam(defaultValue = "20") int size,
                                     @RequestParam(required = false) String q,
                                     @RequestParam(required = false) String status) {
        int limit = pageSize(size);
        int current = Math.max(1, page);
        List<Map<String, Object>> items = new ArrayList<>();
        for (UserRow user : db.searchUsers(q, status, limit, (current - 1) * limit)) {
            items.add(userDto(user));
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("items", items);
        resp.put("total", db.countUsersFiltered(q, status));
        resp.put("page", current);
        resp.put("size", limit);
        return resp;
    }

    @GetMapping("/users/{id}")
    public Map<String, Object> user(@PathVariable String id) {
        return userDto(requireUser(id));
    }

    @PostMapping("/users/{id}/quota/reset")
    public Map<String, Object> resetQuota(@PathVariable String id,
                                          @RequestBody(required = false) Map<String, String> body,
                                          HttpServletRequest request) {
        UserRow user = requireUser(id);
        String date = body == null || body.get("date") == null || body.get("date").isBlank()
                ? today() : parseDate(body.get("date"));
        long before = db.usedTokensOn(id, date);
        long now = System.currentTimeMillis();
        db.resetDailyUsage(id, date, now);
        audit(request, "USER_QUOTA_RESET", "USER", id, Json.write(Map.of(
                "date", date, "beforeUsed", before)));
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("userId", user.id());
        resp.put("date", date);
        resp.put("usedToday", db.usedTokensOn(id, date));
        resp.put("resetAt", now);
        return resp;
    }

    @PutMapping("/users/{id}/budget")
    public Map<String, Object> setBudget(@PathVariable String id,
                                         @RequestBody Map<String, Object> body,
                                         HttpServletRequest request) {
        UserRow user = requireUser(id);
        long budget = parseLong(body.get("dailyBudgetTokens"),
                "dailyBudgetTokens 必须是整数");
        if (budget < 0) {
            throw ApiException.badRequest("INVALID_ARGUMENT", "日预算不能为负数");
        }
        db.updateUserBudget(id, budget);
        audit(request, "USER_BUDGET_SET", "USER", id, Json.write(Map.of(
                "before", user.dailyBudgetTokens(), "after", budget)));
        return userDto(db.getUserById(id));
    }

    @PatchMapping("/users/{id}/status")
    public Map<String, Object> setStatus(@PathVariable String id,
                                         @RequestBody Map<String, String> body,
                                         HttpServletRequest request) {
        UserRow user = requireUser(id);
        String status = body.getOrDefault("status", "").toUpperCase(Locale.ROOT);
        if (!List.of("ACTIVE", "DISABLED").contains(status)) {
            throw ApiException.badRequest("INVALID_ARGUMENT", "status 必须是 ACTIVE 或 DISABLED");
        }
        if ("DISABLED".equals(status) && user.id().equals(admin().id())) {
            throw ApiException.badRequest("INVALID_ARGUMENT", "不能停用当前管理员账号");
        }
        db.updateUserStatus(id, status);

        audit(request, "USER_STATUS_SET", "USER", id, Json.write(Map.of(
                "before", user.status(), "after", status)));
        return userDto(db.getUserById(id));
    }

    @GetMapping("/server-quota")
    public Map<String, Object> serverQuota() {
        QuotaService.ServerSnapshot snapshot = quotaService.serverSnapshot();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("dailyLimit", snapshot.dailyLimit());
        resp.put("used", snapshot.used());
        resp.put("remaining", snapshot.remaining());
        resp.put("date", snapshot.usageDate());
        return resp;
    }

    // ---------------- 邀请码 ----------------

    @GetMapping("/invites")
    public Map<String, Object> invites(@RequestParam(defaultValue = "1") int page,
                                       @RequestParam(defaultValue = "20") int size) {
        int limit = pageSize(size);
        int current = Math.max(1, page);
        List<Map<String, Object>> items = new ArrayList<>();
        for (InviteRow invite : db.listInvites(limit, (current - 1) * limit)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", invite.code());
            item.put("codeMasked", mask(invite.code()));
            item.put("bonusTokens", invite.bonusTokens());
            item.put("status", effectiveStatus(invite));
            item.put("expiresAt", invite.expiresAt());
            item.put("usedBy", invite.usedBy());
            item.put("usedAt", invite.usedAt());
            item.put("batchId", invite.batchId());
            item.put("createdAt", invite.createdAt());
            items.add(item);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("items", items);
        resp.put("total", db.countInvites());
        resp.put("page", current);
        resp.put("size", limit);
        return resp;
    }

    @PostMapping("/invites")
    public Map<String, Object> createInvites(@RequestBody Map<String, Object> body,
                                             HttpServletRequest request) {
        int count = (int) parseLong(body.getOrDefault("count", 1), "count 必须是整数");
        InviteService.Generated generated = invites.generate(admin().id(), count);
        audit(request, "INVITE_CREATE", "INVITE", generated.batchId(), Json.write(Map.of(
                "count", generated.codes().size())));
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("batchId", generated.batchId());
        resp.put("codes", generated.codes());
        resp.put("note", "明文仅本次返回，请立即分发");
        return resp;
    }

    @PatchMapping("/invites/{code}")
    public Map<String, Object> disableInvite(@PathVariable String code,
                                             HttpServletRequest request) {
        invites.disable(code);
        audit(request, "INVITE_DISABLE", "INVITE", mask(code), "{}");
        return Map.of("code", mask(code), "status", "DISABLED");
    }

    // ---------------- 审计 ----------------

    @GetMapping("/audit")
    public Map<String, Object> auditLog(@RequestParam(defaultValue = "1") int page,
                                        @RequestParam(defaultValue = "20") int size) {
        int limit = pageSize(size);
        int current = Math.max(1, page);
        List<Map<String, Object>> items = new ArrayList<>();
        for (AuditRow row : db.listAdminAudits(limit, (current - 1) * limit)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.id());
            item.put("adminUserId", row.adminUserId());
            item.put("action", row.action());
            item.put("targetType", row.targetType());
            item.put("targetId", row.targetId());
            item.put("detail", row.detailJson());
            item.put("createdAt", row.createdAt());
            items.add(item);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("items", items);
        resp.put("total", db.countAdminAudits());
        resp.put("page", current);
        resp.put("size", limit);
        return resp;
    }

    // ---------------- 内部 ----------------

    private Map<String, Object> userDto(UserRow user) {
        long base = user.dailyBudgetTokens() > 0
                ? user.dailyBudgetTokens() : props.quota().dailyTokenLimit();
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", user.id());
        item.put("username", user.username());
        item.put("displayName", user.displayName());
        item.put("role", user.role());
        item.put("status", user.status());
        item.put("dailyBudgetTokens", user.dailyBudgetTokens());
        item.put("bonusTokens", user.bonusTokens());
        item.put("effectiveDailyLimit", base);
        item.put("usedToday", db.usedTokensOn(user.id(), today()));
        item.put("totalUsed", db.totalTokensByUser(user.id()));
        item.put("createdAt", user.createdAt());
        item.put("lastLoginAt", user.lastLoginAt());
        item.put("inviteCode", user.inviteCode());
        return item;
    }

    private UserRow requireUser(String id) {
        UserRow user = db.getUserById(id);
        if (user == null) {
            throw ApiException.notFound("用户不存在");
        }
        return user;
    }

    private UserRow admin() {
        UserRow user = currentUser.get();
        if (user == null || !"ADMIN".equals(user.role())) {
            throw ApiException.forbidden("FORBIDDEN", "需要管理员权限");
        }
        return user;
    }

    private void audit(HttpServletRequest request, String action, String targetType,
                       String targetId, String detailJson) {
        db.insertAdminAudit(Json.id(), admin().id(), action, targetType, targetId, detailJson,
                SessionService.hashIp(request.getRemoteAddr()), System.currentTimeMillis());
    }

    private static int pageSize(int size) {
        return Math.min(100, Math.max(1, size));
    }

    private static long parseLong(Object value, String message) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (RuntimeException e) {
            throw ApiException.badRequest("INVALID_ARGUMENT", message);
        }
    }

    private static String parseDate(String value) {
        try {
            return LocalDate.parse(value.strip()).toString();
        } catch (RuntimeException e) {
            throw ApiException.badRequest("INVALID_ARGUMENT", "日期格式应为 YYYY-MM-DD");
        }
    }

    private static String today() {
        return LocalDate.now().toString();
    }

    private static String effectiveStatus(InviteRow invite) {
        if ("UNUSED".equals(invite.status()) && invite.expiresAt() != null
                && invite.expiresAt() <= System.currentTimeMillis()) {
            return "EXPIRED";
        }
        return invite.status();
    }

    private static String mask(String code) {
        if (code == null || code.length() < 4) {
            return "";
        }
        return code.substring(0, 2) + "****" + code.substring(code.length() - 2);
    }
}