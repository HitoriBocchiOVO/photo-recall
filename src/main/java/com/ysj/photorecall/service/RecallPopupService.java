package com.ysj.photorecall.service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 回忆弹窗的「每天最多一次」占位（SPEC 2026-12-22 §0 第 2/3 条）。
 *
 * <p>占位必须在服务端做（不是前端本地标记），否则清缓存 / 换设备当天会重复弹；
 * 也不能放进程内存（重启即失效、多实例互不可见）。所以用 Redis 的
 * {@code SET key 1 NX EX ttl} 一条命令完成「查 + 占」：</p>
 * <ul>
 *   <li>key = {@code recall:popup:{userId}:{yyyyMMdd}}，日期口径固定 {@code Asia/Shanghai}；</li>
 *   <li>ttl = 距<b>东八区当天 24:00</b> 的秒数 + 300 秒缓冲，最小 60 秒。<b>不能写死 24h</b>：
 *       那样会在次日同一时刻前后少弹一次（跨天边界会随占位时刻漂移）。</li>
 * </ul>
 *
 * <p><b>失败口径：fail-closed</b>（Redis 挂了宁可不弹也不抛）。异常在这里就吞掉并打 warn，
 * 调用方只会拿到 {@code false}，接口正常返回 {@code code=0, show=false}，
 * {@code /api/memory/today} 的大卡也不受影响。代价是 Redis 不可用时 Lettuce 首次连接会等
 * connect timeout（{@code spring.data.redis.timeout=3000ms}），这一次 claim 请求会慢一点。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecallPopupService {

    /**
     * 日期口径固定东八区（服务器时区虽已是 Asia/Shanghai，但这里不依赖默认时区）。
     *
     * <p>全后端的「今天」一律走 {@link #today()}，不要再用 {@code LocalDate.now()}：
     * 入口日期（key 里的日期、ttl 锚点、预计算目标日）必须是同一个时区，
     * 否则 JVM 默认时区不是东八区时会出现「key 记在昨天 → ttl 落到下限 → 同一天重复弹」（CR MINOR-1）。</p>
     */
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /**
     * 东八区的「今天」。{@code /api/memory/today}、弹窗 claim、预计算 Job、启动补偿统一用它，
     * 保证与 Redis key / ttl 的时区锚点完全一致。
     */
    public static LocalDate today() {
        return LocalDate.now(ZONE);
    }

    /** key 里的日期：yyyyMMdd（不跟随 Locale）。 */
    private static final DateTimeFormatter KEY_DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** key 前缀：recall:popup:{userId}:{yyyyMMdd}。 */
    private static final String KEY_PREFIX = "recall:popup:";

    /** ttl 缓冲：占位在次日 0 点之后多活 5 分钟，避免边界上「刚过 0 点还没到次日占位时刻」的空窗。 */
    private static final long TTL_BUFFER_SECONDS = 300L;

    /** ttl 下限：23:59:59 占位时剩余秒数只剩 1 秒，兜底到 60 秒。 */
    private static final long MIN_TTL_SECONDS = 60L;

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 尝试占用「用户 day 这一天的弹窗位」。
     *
     * @param userId 用户 id（令牌里的 userId）
     * @param day    业务日（东八区当天）
     * @return true = 本次抢到了（可以弹）；false = 今天已经弹过 / Redis 不可用（不弹）
     */
    public boolean tryClaim(long userId, LocalDate day) {
        String key = key(userId, day);
        long ttl = ttlSeconds(day);
        try {
            Boolean ok = stringRedisTemplate.opsForValue()
                    .setIfAbsent(key, "1", ttl, TimeUnit.SECONDS);
            if (Boolean.TRUE.equals(ok)) {
                log.info("[弹窗] 占位成功 userId={} day={} key={} ttl={}s", userId, day, key, ttl);
                return true;
            }
            // null 也走这里：不弹（fail-closed），但不算异常
            log.info("[弹窗] 今天已弹过 userId={} day={} key={}", userId, day, key);
            return false;
        } catch (Exception e) {
            // fail-closed：不抛给上层，接口照常返回 show=false；/api/memory/today 不受影响
            // 带异常对象：message 可能为 null（如连接被重置），只打 message 会得到一条空 warn
            log.warn("[弹窗] Redis 异常，本次不弹 userId={} day={}", userId, day, e);
            return false;
        }
    }

    /** key 生成抽出来：日志与占位用同一个方法，避免两处拼 key 拼出差异。 */
    public static String key(long userId, LocalDate day) {
        return KEY_PREFIX + userId + ":" + day.format(KEY_DAY);
    }

    /**
     * 距 {@code day}（东八区）次日 00:00 的秒数 + 300，最小 60。
     *
     * <p>用「现在」而不是固定 86400：占位发生在当天任意时刻，key 必须在该日 24:00 之后很快失效，
     * 次日才能再弹。{@code day} 是过去日期时（不该发生，防御性）秒数为负，落到下限 60。</p>
     */
    static long ttlSeconds(LocalDate day) {
        ZonedDateTime nextMidnight = day.plusDays(1).atStartOfDay(ZONE);
        long remain = Duration.between(ZonedDateTime.now(ZONE), nextMidnight).getSeconds();
        return Math.max(MIN_TTL_SECONDS, remain + TTL_BUFFER_SECONDS);
    }
}
