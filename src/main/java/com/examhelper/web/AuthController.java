package com.examhelper.web;

import com.examhelper.auth.AuthService;
import com.examhelper.auth.SessionService;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.UserRow;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class AuthController {

    private final AuthService authService;
    private final SessionService sessions;
    private final CurrentUser currentUser;
    private final ExamHelperProperties props;
    private final com.examhelper.billing.QuotaService quotaService;
    private final com.examhelper.store.Db db;

    public AuthController(AuthService authService, SessionService sessions,
                          CurrentUser currentUser, ExamHelperProperties props,
                          com.examhelper.billing.QuotaService quotaService,
                          com.examhelper.store.Db db) {
        this.authService = authService;
        this.sessions = sessions;
        this.currentUser = currentUser;
        this.props = props;
        this.quotaService = quotaService;
        this.db = db;
    }

    @PostMapping("/auth/register")
    public ResponseEntity<Map<String, Object>> register(@RequestBody Map<String, String> body,
                                                       HttpServletRequest request,
                                                       HttpServletResponse response) {
        UserRow user = authService.register(body.get("username"), body.get("password"),
                body.get("displayName"), body.get("inviteCode"), ipHash(request));
        String token = sessions.create(user.id());
        sessions.attachCookie(response, token);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("user", publicUser(user)));
    }

    @PostMapping("/auth/login")
    public Map<String, Object> login(@RequestBody Map<String, String> body,
                                     HttpServletRequest request,
                                     HttpServletResponse response) {
        AuthService.LoginResult result = authService.login(body.get("username"),
                body.get("password"), ipHash(request));
        sessions.attachCookie(response, result.token());
        return Map.of("user", publicUser(result.user()));
    }

    @PostMapping("/auth/logout")
    public Map<String, Object> logout(HttpServletRequest request, HttpServletResponse response) {
        authService.logout(sessions.tokenOf(request));
        sessions.clearCookie(response);
        return Map.of("loggedOut", true);
    }

    @PostMapping("/auth/logout-all")
    public Map<String, Object> logoutAll(HttpServletRequest request, HttpServletResponse response) {
        UserRow user = requireUser();
        authService.logoutAll(user.id());
        sessions.clearCookie(response);
        return Map.of("loggedOut", true);
    }

    @GetMapping("/auth/me")
    public Map<String, Object> me() {
        return Map.of("user", publicUser(requireUser()));
    }


    @GetMapping("/me/quota")
    public Map<String, Object> quota() {
        UserRow user = requireUser();
        com.examhelper.billing.QuotaService.Snapshot snapshot = quotaService.snapshot(user.id());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("userId", user.id());
        resp.put("date", java.time.LocalDate.now().toString());
        resp.put("dailyBudgetTokens", snapshot.dailyBudgetTokens());
        resp.put("globalDailyLimit", snapshot.globalDailyLimit());
        resp.put("bonusTokens", snapshot.bonusTokens());
        resp.put("effectiveDailyLimit", snapshot.effectiveDailyLimit());
        resp.put("usedToday", snapshot.usedToday());
        resp.put("actualTokens", snapshot.actualTokens());
        resp.put("estimatedTokens", snapshot.estimatedTokens());
        resp.put("remaining", snapshot.remaining());
        resp.put("totalUsed", db.totalTokensByUser(user.id()));
        com.examhelper.billing.QuotaService.ServerSnapshot server = quotaService.serverSnapshot();
        java.util.Map<String, Object> serverMap = new LinkedHashMap<>();
        serverMap.put("dailyLimit", server.dailyLimit());
        serverMap.put("used", server.used());
        serverMap.put("remaining", server.remaining());
        serverMap.put("date", server.usageDate());
        resp.put("server", serverMap);
        resp.put("resetAt", null);
        return resp;
    }

    private UserRow requireUser() {
        UserRow user = currentUser.get();
        if (user == null) {
            throw ApiException.unauthorized("UNAUTHENTICATED", "未登录或会话已失效");
        }
        return user;
    }

    private static Map<String, Object> publicUser(UserRow user) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", user.id());
        resp.put("username", user.username());
        resp.put("displayName", user.displayName());
        resp.put("role", user.role());
        resp.put("status", user.status());
        resp.put("dailyBudgetTokens", user.dailyBudgetTokens());
        resp.put("bonusTokens", user.bonusTokens());
        resp.put("createdAt", user.createdAt());
        resp.put("lastLoginAt", user.lastLoginAt());
        return resp;
    }

    private static String ipHash(HttpServletRequest request) {
        return SessionService.hashIp(request.getRemoteAddr());
    }
}