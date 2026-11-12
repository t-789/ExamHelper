package com.examhelper.auth;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.model.Models.UserRow;
import com.examhelper.store.Db;
import com.examhelper.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 首次启动创建管理员：用户名默认 admin，密码只来自 EXAMHELPER_ADMIN_PASSWORD。
 * 已存在则不覆盖；未设置密码则跳过并打印指引，绝不内置默认密码。
 */
@Component
public class AdminInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminInitializer.class);

    private final Db db;
    private final PasswordHasher hasher;
    private final ExamHelperProperties props;

    public AdminInitializer(Db db, PasswordHasher hasher, ExamHelperProperties props) {
        this.db = db;
        this.hasher = hasher;
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) {
        ExamHelperProperties.Auth auth = props.auth();
        if (auth == null || !auth.enabled()) {
            return;
        }
        String password = auth.adminPassword();
        if (password == null || password.isBlank()) {
            log.warn("未设置 EXAMHELPER_ADMIN_PASSWORD，跳过管理员初始化；"
                    + "如需管理后台，请设置该环境变量后重启");
            return;
        }
        String username = auth.adminUsername() == null || auth.adminUsername().isBlank()
                ? "admin" : auth.adminUsername().strip().toLowerCase(java.util.Locale.ROOT);
        if (db.getUserByUsername(username) != null) {
            return;
        }
        long now = System.currentTimeMillis();
        db.insertUser(new UserRow("u_" + Json.id(), username, "管理员", hasher.hash(password),
                "ADMIN", "ACTIVE", 0, 0, null, now, null, null, 0, null));
        log.info("已创建管理员账号 {}", username);
    }
}