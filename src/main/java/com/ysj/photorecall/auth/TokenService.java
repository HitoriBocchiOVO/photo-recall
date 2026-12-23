package com.ysj.photorecall.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 设备令牌（v2，SPEC 2026-12-23 §0 第 4 条）：{@code base64(userId.epoch.exp.jti).hmacSha256}。
 *
 * <p>为什么不上一套 JWT 库：只需要"userId + 令牌纪元 + 过期时间 + 随机 jti + 签名"几件事，
 * 引入 JWT 反而多一个依赖与一套坑（算法降级、kid 处理）。这里 60 行够用且可控。</p>
 *
 * <p><b>v2 的三个新载荷</b>：
 * <ul>
 *   <li>{@code epoch} = 签发时该用户的 {@code pr_user.token_epoch}：改密码时 DB 里 +1，
 *       于是该用户此前签发的<b>所有</b>令牌（含其它设备）立即失效，不用维护白名单；</li>
 *   <li>{@code jti} = 32 位 hex 无横线随机串：登出时按它写 Redis 吊销表（一个令牌一个 key，
 *       互不影响），jti 只用于吊销，不参与任何业务身份；</li>
 *   <li>{@code exp} = 过期时间（epoch 秒），口径与 v1 一致（默认 30 天）。</li>
 * </ul>
 *
 * <p><b>兼容旧令牌</b>：存量客户端手里的 2 段 payload {@code userId.exp} 继续有效 ——
 * 按 {@code epoch=0, jti=null} 解析（未改过密码的用户 token_epoch 就是 0，
 * 所以旧令牌在改密码之前一直可用，不需要让所有人重登）。jti 为 null 的令牌无法吊销，只能靠改密码失效。</p>
 *
 * <p>密钥从环境变量 {@code RECALL_TOKEN_SECRET} 读，缺省用开发值 ——
 * 生产环境必须显式配置（否则任何拿到代码的人都能伪造令牌）。</p>
 */
@Component
public class TokenService {

    private static final String HMAC = "HmacSHA256";

    /** 载荷分隔符。注意正则里要写成 {@code "\\."}（{@code split} 收的是正则）。 */
    private static final String SEP = "\\.";

    /** payload 段数：2 = 旧式 {@code userId.exp}；4 = v2 {@code userId.epoch.exp.jti}。 */
    private static final int SEG_LEGACY = 2;
    private static final int SEG_V2 = 4;

    private final byte[] secret;
    private final long ttlSeconds;

    public TokenService(@Value("${recall.auth.secret:dev-secret-change-me}") String secret,
                        @Value("${recall.auth.ttl-seconds:2592000}") long ttlSeconds) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.ttlSeconds = ttlSeconds;
    }

    /**
     * 令牌解析结果。
     *
     * <p>{@code exp} 是过期时间（epoch 秒）—— 登出写吊销表的 TTL 就是用它算的，所以必须带出来。
     * 旧令牌（2 段）解析成 {@code epoch=0, jti=null}。</p>
     */
    public record TokenInfo(long userId, int epoch, String jti, long exp) {
    }

    /** 签发（v2）：默认 30 天（回顾类产品不该让用户反复登录）。 */
    public String issue(long userId, int epoch) {
        long exp = Instant.now().getEpochSecond() + ttlSeconds;
        String jti = UUID.randomUUID().toString().replace("-", "");
        String payload = userId + "." + epoch + "." + exp + "." + jti;
        String body = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return body + "." + sign(body);
    }

    /**
     * 校验并解析令牌。
     *
     * <p>顺序：切分 → 验签 → 解 payload → 段数判定（2 段旧式 / 4 段 v2）→ 过期。
     * 任何一步失败都返回 {@code null}（调用方决定 4010 还是放行），不抛异常 ——
     * 客户端发个乱码 token 不该变成 500。</p>
     *
     * @return 令牌信息；令牌非法 / 过期 / 格式不对返回 null
     */
    public TokenInfo verify(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String[] parts = token.split(SEP);
        if (parts.length != 2) {
            return null;
        }
        // 签名比较用恒定时间比较（CR m-3）：String.equals 是短路比较，理论上是 HMAC 时序侧信道
        if (!MessageDigest.isEqual(
                sign(parts[0]).getBytes(StandardCharsets.UTF_8),
                parts[1].getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        String payload;
        try {
            payload = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            // base64 非法（客户端把 token 拼坏了）→ 与验签失败同口径
            return null;
        }
        String[] kv = payload.split(SEP);
        try {
            long userId;
            int epoch;
            long exp;
            String jti;
            if (kv.length == SEG_LEGACY) {
                // 旧式 userId.exp：没有 epoch 与 jti，按 epoch=0 / jti=null 处理（兼容存量客户端）
                userId = Long.parseLong(kv[0]);
                exp = Long.parseLong(kv[1]);
                epoch = 0;
                jti = null;
            } else if (kv.length == SEG_V2) {
                userId = Long.parseLong(kv[0]);
                epoch = Integer.parseInt(kv[1]);
                exp = Long.parseLong(kv[2]);
                jti = kv[3];
            } else {
                return null;
            }
            if (Instant.now().getEpochSecond() > exp) {
                return null;
            }
            return new TokenInfo(userId, epoch, jti, exp);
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
