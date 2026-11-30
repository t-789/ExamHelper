package com.examhelper.auth;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.demo.DemoCourseProvisioner;
import com.examhelper.model.Models.InviteRow;
import com.examhelper.model.Models.UserRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.examhelper.web.ApiException;
import java.util.Locale;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 注册、登录、登出。登录失败统一文案；连续失败达到阈值后锁定账号。
 * 注册与邀请码兑换在同一事务内完成，避免"码被用掉但用户没建成"。
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final Pattern USERNAME = Pattern.compile("^[a-zA-Z0-9_]{4,32}$");

    public record LoginResult(UserRow user, String token) {
    }

    private final Db db;
    private final PasswordHasher hasher;
    private final InviteService invites;
    private final SessionService sessions;
    private final ExamHelperProperties props;

    @Autowired(required = false)
    private DemoCourseProvisioner demoCourseProvisioner;

    public AuthService(Db db, PasswordHasher hasher, InviteService invites,
                       SessionService sessions, ExamHelperProperties props) {
        this.db = db;
        this.hasher = hasher;
        this.invites = invites;
        this.sessions = sessions;
        this.props = props;
    }

    public UserRow register(String username, String password, String displayName,
                            String inviteCode, String ipHash) {
        String rawName = username == null ? "" : username.strip();
        if (!USERNAME.matcher(rawName).matches()) {
            throw ApiException.badRequest("INVALID_ARGUMENT",
                    "用户名需为 4–32 位字母、数字或下划线");
        }
        String normalized = rawName.toLowerCase(Locale.ROOT);
        validatePassword(normalized, password);
        if (db.getUserByUsername(normalized) != null) {
            throw ApiException.conflict("USERNAME_TAKEN", "用户名已存在");
        }
        boolean needInvite = props.invite() != null && props.invite().required();
        boolean hasInvite = inviteCode != null && !inviteCode.isBlank();
        InviteRow invite = null;
        if (needInvite || hasInvite) {
            invite = invites.check(inviteCode);
        }
        String passwordHash = hasher.hash(password);
        long now = System.currentTimeMillis();
        UserRow user = new UserRow("u_" + Json.id(), normalized,
                displayName == null || displayName.isBlank() ? rawName : displayName.strip(),
                passwordHash, "USER", "ACTIVE", 0, 0,
                invite == null ? null : mask(invite.code()), now, null, ipHash, 0, null);
        InviteRow pending = invite;
        db.inTransaction(() -> {
            db.insertUser(user);
            if (pending != null) {
                invites.apply(pending, user.id());
            }
        });
        if (demoCourseProvisioner != null) {
            try {
                demoCourseProvisioner.provisionForUser(user.id());
            } catch (Exception e) {
                log.warn("预置示例课程失败 user={}", user.id(), e);
            }
        }
        return db.getUserById(user.id());
    }

    public LoginResult login(String username, String password, String ipHash) {
        String normalized = username == null ? "" : username.strip().toLowerCase(Locale.ROOT);
        UserRow user = db.getUserByUsername(normalized);
        long now = System.currentTimeMillis();
        if (user == null) {
            throw invalidCredentials();
        }
        if (user.lockedUntil() != null && user.lockedUntil() > now) {
            throw ApiException.rateLimited("登录失败次数过多，请稍后再试");
        }
        if (!hasher.verify(password, user.passwordHash())) {
            int failed = user.failedLoginCount() + 1;
            int threshold = Math.max(1, props.auth().loginMaxFailures());
            Long lockedUntil = failed >= threshold
                    ? now + Math.max(1, props.auth().loginLockMinutes()) * 60_000L
                    : null;
            db.updateUserLoginFailure(user.id(), failed, lockedUntil);
            throw invalidCredentials();
        }
        if (!"ACTIVE".equals(user.status())) {
            throw ApiException.forbidden("USER_DISABLED", "账号已停用");
        }
        db.updateUserLoginSuccess(user.id(), now, ipHash);
        String token = sessions.create(user.id());
        return new LoginResult(db.getUserById(user.id()), token);
    }

    public void logout(String token) {
        sessions.revoke(token);
    }

    public void logoutAll(String userId) {
        sessions.revokeAll(userId);
    }


    private void validatePassword(String username, String password) {
        if (password == null || password.length() < 8) {
            throw ApiException.badRequest("PASSWORD_WEAK", "密码至少 8 位");
        }
        boolean letter = password.chars().anyMatch(Character::isLetter);
        boolean digit = password.chars().anyMatch(Character::isDigit);
        if (!letter || !digit) {
            throw ApiException.badRequest("PASSWORD_WEAK", "密码必须同时包含字母和数字");
        }
        if (password.equalsIgnoreCase(username)) {
            throw ApiException.badRequest("PASSWORD_WEAK", "密码不能与用户名相同");
        }
    }

    private static ApiException invalidCredentials() {
        return ApiException.unauthorized("INVALID_CREDENTIALS", "用户名或密码错误");
    }

    /** 只在用户表留痕，不保存完整邀请码。 */
    private static String mask(String code) {
        if (code == null || code.length() < 4) {
            return null;
        }
        return code.substring(0, 2) + "****" + code.substring(code.length() - 2);
    }
}