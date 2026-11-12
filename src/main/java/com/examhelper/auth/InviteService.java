package com.examhelper.auth;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.InviteRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import com.examhelper.web.ApiException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * 邀请码：8 位 A-Z0-9，必须同时含大写字母与数字；全局唯一、一次性兑换、可停用/过期。
 * 所有无效情形统一返回 INVITE_INVALID，避免被枚举。
 */
@Service
public class InviteService {

    private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final Pattern FORMAT = Pattern.compile("^(?=.*[A-Z])(?=.*[0-9])[A-Z0-9]{8}$");
    private static final int MAX_ATTEMPTS = 5;

    public record Generated(String batchId, List<String> codes) {
    }

    private final Db db;
    private final ExamHelperProperties props;
    private final SecureRandom random = new SecureRandom();

    public InviteService(Db db, ExamHelperProperties props) {
        this.db = db;
        this.props = props;
    }

    public Generated generate(String adminId, int count) {
        int max = Math.max(1, props.invite().maxGeneratePerRequest());
        if (count < 1 || count > max) {
            throw ApiException.badRequest("INVALID_ARGUMENT",
                    "单次生成数量必须在 1–" + max + " 之间");
        }
        String batchId = "b_" + Json.id();
        List<String> codes = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < count; i++) {
            String code = generateUnique();
            db.insertInvite(new InviteRow(code, 0, "UNUSED", null, adminId,
                    null, null, batchId, now));
            codes.add(code);
        }
        return new Generated(batchId, codes);
    }

    /** 只读校验；无效码统一文案。 */
    public InviteRow check(String code) {
        if (code == null || code.isBlank()) {
            throw invalid();
        }
        InviteRow invite = db.getInvite(code.strip().toUpperCase(Locale.ROOT));
        if (invite == null) {
            throw invalid();
        }
        if (!"UNUSED".equals(invite.status())) {
            throw invalid();
        }
        if (invite.expiresAt() != null && invite.expiresAt() <= System.currentTimeMillis()) {
            throw invalid();
        }
        return invite;
    }

    /** 必须在事务内调用：条件更新只完成一次性注册绑定，不改变任何额度。 */
    public void apply(InviteRow invite, String userId) {
        int updated = db.markInviteUsed(invite.code(), userId, System.currentTimeMillis());
        if (updated != 1) {
            throw invalid();
        }
    }

    public void disable(String code) {
        if (code == null || code.isBlank()) {
            throw invalid();
        }
        db.disableInvite(code.strip().toUpperCase(Locale.ROOT));
    }

    private String generateUnique() {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            String code = randomCode();
            if (db.getInvite(code) == null) {
                return code;
            }
        }
        throw new ApiException(500, "INVITE_GENERATE_FAILED", "邀请码生成冲突，请重试");
    }

    private String randomCode() {
        while (true) {
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 8; i++) {
                sb.append(CHARS.charAt(random.nextInt(CHARS.length())));
            }
            if (FORMAT.matcher(sb).matches()) {
                return sb.toString();
            }
        }
    }

    private static ApiException invalid() {
        return ApiException.badRequest("INVITE_INVALID", "邀请码无效或不可用");
    }
}