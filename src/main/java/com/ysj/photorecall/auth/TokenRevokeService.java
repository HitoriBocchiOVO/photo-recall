package com.ysj.photorecall.auth;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 令牌吊销表（登出用，SPEC 2026-12-23 §0 第 5 条）。
 *
 * <p>为什么放 Redis：JVM 进程内存重启即失效、多实例互不可见 —— 与
 * {@code RecallPopupService} 同一套取舍，所以也用<b>同一个</b> {@link StringRedisTemplate}。</p>
 *
 * <p>key = {@code recall:token:revoked:{jti}}，value 恒 {@code "1"}，
 * TTL = 令牌剩余有效期（至少 1 秒）—— 令牌自然过期后 key 也就没意义了，不留垃圾。
 * 一个令牌一个 key（jti 随机），所以 A 登出不会影响 B 的令牌。</p>
 *
 * <p><b>失败口径：fail-open</b>（与弹窗的 fail-closed 相反）。Redis 挂了：
 * <ul>
 *   <li>{@link #revoke} 只 {@code log.warn}，绝不抛 —— 用户的登出不能被 Redis 抖动变成失败，
 *       前端还要清本地 token 并回到匿名会话；</li>
 *   <li>{@link #isRevoked} 异常时按"未吊销"放行 + {@code log.warn} —— 宁可让一个已登出的令牌
 *       多活到过期，也不能因为 Redis 挂掉让所有用户都 4010 登不进来。</li>
 * </ul>
 * （改密码的失效靠 DB 的 {@code token_epoch}，不受 Redis 是否可用影响。）</p>
 *
 * <p><b>短时熔断（CR M-2）</b>：fail-open 只保「不拦」，不保「不慢」—— Redis 慢/挂时
 * {@code hasKey} 要等满 {@code spring.data.redis.timeout}（3000ms）才抛，而 {@code isRevoked}
 * 在每个请求上都跑（含 {@code /api/photo/**\/thumb} 这种一次几十个图片请求的路径），
 * 一次 Redis 抖动会被放大成全站线程池耗尽。所以这里做<b>5 秒熔断</b>：
 * 查询抛异常后记下熔断截止时间，窗口内<b>直接跳过 Redis、按未吊销放行</b>，窗口过后再试一次
 * （重试成功即自然恢复，再失败就再熔断 5 秒）。语义仍是 fail-open，最坏代价是已登出令牌多活几秒。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TokenRevokeService {

    /** key 前缀：recall:token:revoked:{jti}。 */
    public static final String KEY_PREFIX = "recall:token:revoked:";

    /** TTL 下限：令牌快过期时剩余秒数可能 <= 0，兜底到 1 秒（不能写 0，那等于没写）。 */
    private static final long MIN_TTL_SECONDS = 1L;

    /** 熔断窗口：查询抛一次异常后，这么久之内不再访问 Redis（直接按未吊销放行）。 */
    private static final long CIRCUIT_OPEN_MILLIS = 5_000L;

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 熔断截止时间（{@code System.currentTimeMillis()} 口径，0 = 未熔断）。
     * 用 {@link AtomicLong} 而不是 volatile long：多个请求线程会并发续期，要保证写入原子。
     */
    private final AtomicLong circuitOpenUntil = new AtomicLong(0L);

    /** key 生成抽出来：写与查用同一个方法，避免两处拼 key 拼出差异。 */
    public static String key(String jti) {
        return KEY_PREFIX + jti;
    }

    /**
     * 吊销一个令牌。
     *
     * @param jti        令牌 id（{@code TokenInfo.jti()}，非空才调用）
     * @param ttlSeconds 剩余有效期（秒）；<=0 也至少存 1 秒
     */
    public void revoke(String jti, long ttlSeconds) {
        if (jti == null || jti.isBlank()) {
            return;
        }
        long ttl = Math.max(MIN_TTL_SECONDS, ttlSeconds);
        try {
            stringRedisTemplate.opsForValue().set(key(jti), "1", Duration.ofSeconds(ttl));
            log.info("[令牌] 已吊销 jti={} ttl={}s", jti, ttl);
        } catch (Exception e) {
            // fail-open：登出不能因 Redis 抖动失败；带异常对象，message 可能为 null
            log.warn("[令牌] 吊销写入失败（按未吊销处理）jti={}", jti, e);
        }
    }

    /**
     * 是否已被吊销。
     *
     * <p>熔断中（上次查询抛异常后 5 秒内）<b>直接返回 false，不访问 Redis</b> ——
     * 见类注释「短时熔断」。</p>
     *
     * @return true = 已吊销；false = 未吊销 / Redis 不可用 / 熔断中（fail-open）
     */
    public boolean isRevoked(String jti) {
        if (jti == null || jti.isBlank()) {
            return false;
        }
        if (System.currentTimeMillis() < circuitOpenUntil.get()) {
            // 熔断窗口内：跳过 Redis，按未吊销放行（窗口过后自然再试一次）
            return false;
        }
        try {
            return Boolean.TRUE.equals(stringRedisTemplate.hasKey(key(jti)));
        } catch (Exception e) {
            // 开熔断：接下来 5 秒不再为每个请求等满 Redis 超时
            circuitOpenUntil.set(System.currentTimeMillis() + CIRCUIT_OPEN_MILLIS);
            log.warn("[令牌] 吊销查询失败（按未吊销放行）jti={}", jti, e);
            return false;
        }
    }
}
