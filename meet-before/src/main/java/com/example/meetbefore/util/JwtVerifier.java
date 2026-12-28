package com.example.meetbefore.util;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;

/**
 * 校验旧服务（my-jwt，jjwt HS512）签发的 JWT。
 * 只做“签名 + 过期时间”校验，校验通过返回 subject（用户名），否则返回 null。
 *
 * <p>密钥为旧服务 application.yml 里的 jwt.base64-secret（Base64 解码后作为 HMAC-SHA512 的 key）。
 */
public final class JwtVerifier {

    private final byte[] key;

    public JwtVerifier(String base64Secret) {
        // 未配置密钥时 key 为 null，所有 token 一律判为无效（不会抛异常）
        if (base64Secret == null || base64Secret.trim().isEmpty()) {
            this.key = null;
        } else {
            this.key = Base64.getDecoder().decode(base64Secret.trim());
        }
    }

    /**
     * @param token 可以是裸 token，也可以是 "Bearer xxx"
     * @return 用户名；无效/过期返回 null
     */
    public String verify(String token) {
        try {
            if (token == null || key == null) {
                return null;
            }
            String t = token.trim();
            if (t.regionMatches(true, 0, "Bearer ", 0, 7)) {
                t = t.substring(7).trim();
            }
            String[] parts = t.split("\\.");
            if (parts.length != 3) {
                return null;
            }

            byte[] signingInput = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
            byte[] signature = Base64.getUrlDecoder().decode(parts[2]);

            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(key, "HmacSHA512"));
            byte[] expected = mac.doFinal(signingInput);
            if (!MessageDigest.isEqual(signature, expected)) {
                return null;
            }

            Map<String, Object> claims = Json.parseObject(
                    new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
            if (claims == null) {
                return null;
            }
            Object exp = claims.get("exp");
            if (exp instanceof Number && ((Number) exp).longValue() * 1000L < System.currentTimeMillis()) {
                return null; // 已过期
            }
            Object sub = claims.get("sub");
            return sub == null ? null : String.valueOf(sub);
        } catch (Exception e) {
            return null;
        }
    }
}
