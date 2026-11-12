package com.examhelper.auth;

import com.examhelper.config.ExamHelperProperties;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.springframework.stereotype.Component;

/**
 * PBKDF2-HMAC-SHA256 加盐哈希。存储格式：pbkdf2$迭代次数$盐$摘要（Base64URL 无填充）。
 * 禁止明文、可逆加密与 MD5/SHA1；校验使用常量时间比较。
 */
@Component
public class PasswordHasher {

    private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final String PREFIX = "pbkdf2";
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;
    private static final int MIN_ITERATIONS = 100_000;

    private final int iterations;
    private final SecureRandom random = new SecureRandom();

    public PasswordHasher(ExamHelperProperties props) {
        int configured = props.auth() == null || props.auth().pbkdf2Iterations() <= 0
                ? MIN_ITERATIONS : props.auth().pbkdf2Iterations();
        this.iterations = Math.max(MIN_ITERATIONS, configured);
    }

    public String hash(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException("密码不能为空");
        }
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        byte[] digest = pbkdf2(raw.toCharArray(), salt, iterations);
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return PREFIX + "$" + iterations + "$" + encoder.encodeToString(salt)
                + "$" + encoder.encodeToString(digest);
    }

    public boolean verify(String raw, String stored) {
        if (raw == null || stored == null || !stored.toLowerCase(Locale.ROOT).startsWith(PREFIX + "$")) {
            return false;
        }
        String[] parts = stored.split("\\$");
        if (parts.length != 4) {
            return false;
        }
        try {
            int rounds = Integer.parseInt(parts[1]);
            byte[] salt = Base64.getUrlDecoder().decode(parts[2]);
            byte[] expected = Base64.getUrlDecoder().decode(parts[3]);
            byte[] actual = pbkdf2(raw.toCharArray(), salt, rounds);
            return MessageDigest.isEqual(expected, actual);
        } catch (RuntimeException e) {
            return false;
        }
    }

    public boolean isHashed(String value) {
        return value != null && value.toLowerCase(Locale.ROOT).startsWith(PREFIX + "$");
    }

    private static byte[] pbkdf2(char[] password, byte[] salt, int rounds) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, rounds, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("密码哈希计算失败", e);
        } finally {
            spec.clearPassword();
        }
    }
}