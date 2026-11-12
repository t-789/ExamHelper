package com.examhelper.web;

import com.examhelper.auth.SessionService;
import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.UserRow;
import com.examhelper.util.Json;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 会话与角色校验。放行健康检查与登录/注册；其余 /api/** 必须携带有效会话。
 * 管理员接口在服务端二次校验，前端隐藏菜单不作为安全边界。
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    public static final String USER_ATTR = "eh.user";

    private final SessionService sessions;
    private final ExamHelperProperties props;

    public AuthInterceptor(SessionService sessions, ExamHelperProperties props) {
        this.sessions = sessions;
        this.props = props;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response,
                             Object handler) throws Exception {
        if (props.auth() == null || !props.auth().enabled()) {
            return true;
        }
        if (props.auth().csrfEnabled() && isWrite(request.getMethod())
                && !"XMLHttpRequest".equals(request.getHeader("X-Requested-With"))) {
            writeError(response, 403, "FORBIDDEN", "缺少 CSRF 校验头");
            return false;
        }
        String path = request.getRequestURI();
        if ("/api/health".equals(path) || "/api/auth/login".equals(path)
                || "/api/auth/register".equals(path)) {
            return true;
        }
        String token = sessions.tokenOf(request);
        SessionService.AuthContext context = sessions.resolve(token);
        if (context == null) {
            writeError(response, 401, "UNAUTHENTICATED", "未登录或会话已失效");
            return false;
        }
        UserRow user = context.user();
        if (!"ACTIVE".equals(user.status())) {
            sessions.revoke(token);
            writeError(response, 403, "USER_DISABLED", "账号已停用");
            return false;
        }
        request.setAttribute(USER_ATTR, user);
        if (path.startsWith("/api/admin/") && !"ADMIN".equals(user.role())) {
            writeError(response, 403, "FORBIDDEN", "需要管理员权限");
            return false;
        }
        return true;
    }

    private static void writeError(HttpServletResponse response, int status, String code,
                                   String message) throws Exception {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(Json.write(Map.of("error", message, "code", code)));
    }

    private static boolean isWrite(String method) {
        return "POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method) || "DELETE".equalsIgnoreCase(method);
    }
}