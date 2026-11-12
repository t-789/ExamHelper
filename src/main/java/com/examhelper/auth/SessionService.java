package com.examhelper.auth;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.SessionRow;
import com.examhelper.model.Models.UserRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * 服务端会话：Cookie 只存 256 bit 随机值，库中存其 SHA-256。
 * 登录成功即新建会话（防会话固定），登出/停用可即时撤销。
 */
@Component
public class SessionService {

    public static final String COOKIE = "EH_SESSION";

    public record AuthContext(UserRow user, String sessionHash) {
    }

    private final Db db;
    private final ExamHelperProperties props;
    private final SecureRandom random = new SecureRandom();

    public SessionService(Db db, ExamHelperProperties props) {
        this.db = db;
        this.props = props;
    }

    public String create(String userId) {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String hash = sha256(token);
        long now = System.currentTimeMillis();
        long ttl = Math.max(1, props.auth().sessionTtlHours()) * 3_600_000L;
        db.insertSession(new SessionRow(hash, userId, now, now, now + ttl, false));
        return token;
    }

    /** 有效会话返回用户；过期、撤销、用户不存在或停用时返回 null。 */
    public AuthContext resolve(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String hash = sha256(token);
        SessionRow session = db.findSession(hash);
        long now = System.currentTimeMillis();
        if (session == null || session.revoked() || session.expiresAt() <= now) {
            return null;
        }
        UserRow user = db.getUserById(session.userId());
        if (user == null) {
            return null;
        }
        db.touchSession(hash, now);
        return new AuthContext(user, hash);
    }

    public void revoke(String token) {
        if (token != null && !token.isBlank()) {
            db.revokeSession(sha256(token));
        }
    }

    public void revokeAll(String userId) {
        db.revokeUserSessions(userId);
    }

    public String tokenOf(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (COOKIE.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    public void attachCookie(HttpServletResponse response, String token) {
        long ttl = Math.max(1, props.auth().sessionTtlHours()) * 3600L;
        ResponseCookie cookie = ResponseCookie.from(COOKIE, token)
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(ttl)
                .secure(props.auth().cookieSecure())
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public void clearCookie(HttpServletResponse response) {
        ResponseCookie cookie = ResponseCookie.from(COOKIE, "")
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(0)
                .secure(props.auth().cookieSecure())
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    public static String hashIp(String ip) {
        if (ip == null || ip.isBlank()) {
            return null;
        }
        return sha256("eh-ip:" + ip).substring(0, 32);
    }

    public static String newId() {
        return Json.id();
    }
}