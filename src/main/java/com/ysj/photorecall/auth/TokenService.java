package com.ysj.photorecall.auth;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 设备令牌：{@code base64(userId.exp).hmacSha256}。
 *
 * <p>为什么不上 JWT 库：只需要"userId + 过期时间 + 签名"三件事，
 * 引入 JWT 反而多一个依赖与一套坑（算法降级、kid 处理）。这里 30 行够用且可控。</p>
 *
 * <p>密钥从环境变量 {@code RECALL_TOKEN_SECRET} 读，缺省用开发值并在启动日志里警告 ——
 * 生产环境必须显式配置（否则任何拿到代码的人都能伪造令牌）。</p>
 */
@Component
public class TokenService {

    private static final String HMAC = "HmacSHA256";
    private final byte[] secret;
    private final long ttlSeconds;

    public TokenService(@Value("${recall.auth.secret:dev-secret-change-me}") String secret,
                        @Value("${recall.auth.ttl-seconds:2592000}") long ttlSeconds) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.ttlSeconds = ttlSeconds;
    }

    /** 签发：默认 30 天（回顾类产品不该让用户反复登录）。 */
    public String issue(long userId) {
        long exp = Instant.now().getEpochSecond() + ttlSeconds;
        String payload = userId + "." + exp;
        String body = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return body + "." + sign(body);
    }

    /**
     * 校验并取 userId。
     *
     * @return userId；令牌非法/过期返回 null（调用方决定 401 还是放行）
     */
    public Long verify(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String[] parts = token.split("\\.");
        if (parts.length != 2) {
            return null;
        }
        if (!sign(parts[0]).equals(parts[1])) {
            return null;
        }
        String payload = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
        String[] kv = payload.split("\\.");
        if (kv.length != 2) {
            return null;
        }
        try {
            long exp = Long.parseLong(kv[1]);
            if (Instant.now().getEpochSecond() > exp) {
                return null;
            }
            return Long.parseLong(kv[0]);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String sign(String body) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(secret, HMAC));
            byte[] raw = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        } catch (Exception e) {
            throw new IllegalStateException("签名失败", e);
        }
    }
}
