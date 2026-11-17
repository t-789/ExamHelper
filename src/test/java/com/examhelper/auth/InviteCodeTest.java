package com.examhelper.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.store.Db;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 邀请码格式与唯一性：8 位 A-Z0-9，同时含大写字母与数字。 */
class InviteCodeTest {

    private static final Pattern FORMAT = Pattern.compile("^(?=.*[A-Z])(?=.*[0-9])[A-Z0-9]{8}$");

    @TempDir
    Path dir;

    @Test
    void generateThousandCodesWithValidFormatAndNoDuplicates() {
        Db db = new Db(props());
        db.init();
        InviteService invites = new InviteService(db, props());
        Set<String> all = new HashSet<>();
        for (int batch = 0; batch < 20; batch++) {
            List<String> codes = invites.generate("u_admin", 50).codes();
            assertEquals(50, codes.size());
            for (String code : codes) {
                assertEquals(8, code.length(), "长度必须为 8：" + code);
                assertTrue(FORMAT.matcher(code).matches(), "格式不合法：" + code);
                assertTrue(all.add(code), "出现重复码：" + code);
                var stored = db.getInvite(code);
                assertEquals(0L, stored.bonusTokens(), "邀请码不得携带奖励额度：" + code);
                assertTrue(stored.expiresAt() == null, "邀请码应永久有效：" + code);
            }
        }
        assertEquals(1000, all.size());
    }

    private ExamHelperProperties props() {
        return new ExamHelperProperties(dir.toString(), "",
                new ExamHelperProperties.Llm("", "", "flash", "pro", 180, "true", 3),
                new ExamHelperProperties.Index(20, 3, "auto", 6144),
                new ExamHelperProperties.Plan(4000, "standard", 30),
                new ExamHelperProperties.Retrieve(8),
                new ExamHelperProperties.Write(3000, 12000),
                new ExamHelperProperties.Review(false, 1, 400, ""),
                new ExamHelperProperties.Quota(false, 200000, 1000000, 200, 2000000),
                new ExamHelperProperties.Baseline(0.7, 0.7),
                new ExamHelperProperties.Auth(true, 168, 5, 15, "admin", "", 100000, false, false),
                new ExamHelperProperties.Invite(8, 50000L, 50, true));
    }
}