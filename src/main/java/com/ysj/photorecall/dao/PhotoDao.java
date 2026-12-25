package com.ysj.photorecall.dao;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * 照片 + 时间线 + 那年今日的全部取数都在这里。
 *
 * <p>三条硬约束（见 02-ARCHITECTURE §4）：
 * <br>① 只存缩略图（thumb_key），不存原图；
 * <br>② pHash 相似比对只在"分段桶"内做，不做全表两两比对；
 * <br>③ 列表分页用游标（shot_day + id），不用 offset。</p>
 */
@Repository
@RequiredArgsConstructor
public class PhotoDao {

    private final JdbcTemplate jdbc;

    public static final RowMapper<PhotoRow> MAPPER = (rs, i) -> new PhotoRow(
            rs.getLong("id"),
            rs.getDate("shot_day") == null ? null : rs.getDate("shot_day").toLocalDate(),
            rs.getString("thumb_key"),
            rs.getString("dev_model"),
            rs.getString("city"),
            rs.getInt("width"),
            rs.getInt("height"),
            rs.getString("filter_id"),
            nullableInt(rs, "filter_version"),
            nullableInt(rs, "filter_strength"));

    /**
     * 可空整数列的安全读法：{@code TINYINT UNSIGNED NULL} 用 {@code getInt} 读成 0 分不清
     * 「原片（NULL）」和「version=0」，所以必须再看 {@code wasNull()}。
     */
    private static Integer nullableInt(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        int v = rs.getInt(column);
        return rs.wasNull() ? null : v;
    }

    /** 精确去重：同用户同文件哈希（<b>必须排除软删</b>，否则删掉的照片再也导入不回来）。 */
    public boolean existsByHash(long userId, String fileHash) {
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pr_photo WHERE user_id = ? AND file_hash = ? AND deleted = 0",
                Integer.class, userId, fileHash);
        return c != null && c > 0;
    }

    /** 相似去重：先按某一段的 16bit 值取同桶候选，再在内存里算汉明距离。 */
    public List<Candidate> candidatesInBucket(long userId, int partNo, int partValue, int limit) {
        return jdbc.query(
                "SELECT p.id, p.phash FROM pr_phash_bucket b "
                        + "JOIN pr_photo p ON p.id = b.photo_id "
                        + "WHERE b.user_id = ? AND b.part_no = ? AND b.part_value = ? AND p.deleted = 0 LIMIT ?",
                (rs, i) -> new Candidate(rs.getLong("id"), rs.getString("phash")),
                userId, partNo, partValue, limit);
    }

    /**
     * 插入照片并返回 id；同时写四个 pHash 桶和一个按天聚合。
     *
     * <p>{@code filterId/filterVersion/filterStrength} 三列一起写（SPEC 2026-12-22 §0 第 4 条）：
     * 原片时三个都是 null；有滤镜时 strength 是归一后的 0..100（缺省 100 由 service 兜底）。</p>
     */
    public long insert(long userId, String fileHash, String phash, LocalDate shotDay,
                       String thumbKey, int thumbSize, int width, int height,
                       String devModel, String city,
                       String filterId, Integer filterVersion, Integer filterStrength) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO pr_photo (user_id, file_hash, phash, shot_day, shot_time, tz_offset, "
                            + "width, height, thumb_key, thumb_size, dev_model, city, "
                            + "filter_id, filter_version, filter_strength) "
                            + "VALUES (?,?,?,?,?,480,?,?,?,?,?,?,?,?,?)",
                    new String[]{"id"});
            ps.setLong(1, userId);
            ps.setString(2, fileHash);
            ps.setString(3, phash);
            ps.setDate(4, java.sql.Date.valueOf(shotDay));
            ps.setTimestamp(5, java.sql.Timestamp.valueOf(shotDay.atStartOfDay()));
            ps.setInt(6, width);
            ps.setInt(7, height);
            ps.setString(8, thumbKey);
            ps.setInt(9, thumbSize);
            ps.setString(10, devModel);
            ps.setString(11, city);
            ps.setString(12, filterId);
            if (filterVersion == null) {
                ps.setNull(13, java.sql.Types.TINYINT);
            } else {
                ps.setInt(13, filterVersion);
            }
            if (filterStrength == null) {
                ps.setNull(14, java.sql.Types.TINYINT);
            } else {
                ps.setInt(14, filterStrength);
            }
            return ps;
        }, kh);
        Number key = kh.getKey();
        if (key == null) {
            throw new IllegalStateException("pr_photo 插入失败");
        }
        long photoId = key.longValue();

        // 4 段桶：每段 16bit，值域按 short 存（-32768~32767），保证与 SQL 侧一致
        for (int part = 0; part < 4; part++) {
            int seg = (int) Long.parseLong(phash.substring(part * 4, part * 4 + 4), 16);
            short v = (short) seg;
            jdbc.update("INSERT INTO pr_phash_bucket (user_id, part_no, part_value, photo_id) VALUES (?,?,?,?)",
                    userId, part, v, photoId);
        }

        jdbc.update("INSERT INTO pr_timeline_day (user_id, day, photo_count) VALUES (?,?,1) "
                + "ON DUPLICATE KEY UPDATE photo_count = photo_count + 1", userId, java.sql.Date.valueOf(shotDay));

        return photoId;
    }

    public PhotoRow findById(long userId, long id) {
        List<PhotoRow> rows = jdbc.query(
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height, filter_id, filter_version, filter_strength "
                        + "FROM pr_photo WHERE user_id = ? AND id = ? AND deleted = 0", MAPPER, userId, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 按 id 取照片行，<b>不限所有者</b>（家庭共享相册的缩略图授权用，SPEC 2026-12-23b §二.4）。
     *
     * <p>只给「已经通过 {@code FamilyDao.canViewPhoto} 授权」的调用方用 ——
     * 这里没有任何用户隔离条件，<b>不要</b>在没做权限判断的地方直接调它。</p>
     *
     * <p>过滤口径与 {@link #findById} 一致：{@code deleted = 0 AND dup_of IS NULL}
     * （软删 / 被判重复的残留行不算「看得见」）。</p>
     */
    public PhotoRow findByIdAny(long id) {
        List<PhotoRow> rows = jdbc.query(
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height, filter_id, filter_version, filter_strength "
                        + "FROM pr_photo WHERE id = ? AND deleted = 0 AND dup_of IS NULL", MAPPER, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 时间线游标页：shot_day desc, id desc。 */
    public List<PhotoRow> page(long userId, LocalDate cursorDay, Long cursorId, int size) {
        String sql = "SELECT id, shot_day, thumb_key, dev_model, city, width, height, filter_id, filter_version, filter_strength FROM pr_photo "
                + "WHERE user_id = ? AND dup_of IS NULL AND deleted = 0 "
                + (cursorDay == null ? "" : "AND (shot_day < ? OR (shot_day = ? AND id < ?)) ")
                + "ORDER BY shot_day DESC, id DESC LIMIT ?";
        if (cursorDay == null) {
            return jdbc.query(sql, MAPPER, userId, size);
        }
        return jdbc.query(sql, MAPPER, userId, java.sql.Date.valueOf(cursorDay),
                java.sql.Date.valueOf(cursorDay), cursorId, size);
    }

    /** 「未知地点」桶的固定 key（city 为 NULL 或 TRIM 后为空都归它，见 SPEC 2026-12-17 §0 第 3 条）。 */
    public static final String UNKNOWN_KEY = "__unknown__";

    /**
     * 按地点聚合：每桶的张数、最早/最晚 shot_day、以及封面照片 id。
     *
     * <p>为什么未知桶在 Java 里合并而不是交给 SQL：{@code GROUP BY TRIM(city)} 会把 NULL 与 ''
     * 算成两组（MySQL 里 NULL 与空串不相等），直接返回会出现两条「未知地点」。
     * SPEC §0 第 3 条要求未知桶只有一条，所以这里按 {@link #UNKNOWN_KEY} 归并
     * （count 相加、MIN/MAX 取并集）。注意这里的合并口径必须与 {@link #placePage} 的 WHERE 谓词一致，
     * 否则列表里的张数和点进去看到的照片会对不上。</p>
     *
     * <p>封面色没有塞进聚合 SQL：MySQL 8 的窗口函数能做，但会和 {@link #page} 的排序各写一遍，
     * 将来改排序必然漏一处。这里直接复用 {@link #placePage} 取该桶第一张
     * （ORDER BY shot_day DESC, id DESC LIMIT 1），排序口径只有一份。桶的数量级是「一个用户去过的省市」，
     * 几十条 N+1 查询可以接受。</p>
     */
    public List<PlaceBucket> placeSummaries(long userId) {
        List<PlaceBucket> raw = jdbc.query(
                "SELECT TRIM(city) AS city_key, COUNT(*) AS c, MIN(shot_day) AS first_day, MAX(shot_day) AS last_day "
                        + "FROM pr_photo WHERE user_id = ? AND dup_of IS NULL AND deleted = 0 "
                        + "GROUP BY TRIM(city)",
                (rs, i) -> new PlaceBucket(
                        normalizePlaceKey(rs.getString("city_key")),
                        rs.getInt("c"),
                        toLocalDate(rs.getDate("first_day")),
                        toLocalDate(rs.getDate("last_day")),
                        0L, null, null, null),
                userId);

        // NULL 组与空串组（TRIM 后为 ''）合并成同一条未知桶（LinkedHashMap 只为保持稳定顺序，最终排序在 service 里做）
        Map<String, PlaceBucket> merged = new LinkedHashMap<>();
        for (PlaceBucket b : raw) {
            merged.merge(b.key(), b, (a, c) -> new PlaceBucket(a.key(), a.count() + c.count(),
                    earlier(a.firstDay(), c.firstDay()), later(a.lastDay(), c.lastDay()), 0L, null, null, null));
        }

        List<PlaceBucket> out = new ArrayList<>(merged.size());
        for (PlaceBucket b : merged.values()) {
            List<PhotoRow> newest = placePage(userId, b.key(), null, null, 1);
            PhotoRow cover = newest.isEmpty() ? null : newest.get(0);
            long coverId = cover == null ? 0L : cover.id();
            // 封面那张的滤镜跟着一起带出去：地点列表的封面缩略图也要套滤镜（SPEC 2026-12-22 §0 第 8 条）
            // 强度同理（SPEC 2026-12-22 第 2 批 §0 第 4 条）：这里给库里的原值（可能为 NULL=存量行），
            // 「原片省略 / 存量 NULL 按 100」的展示口径统一在 service 的 placeList 里落（与 PhotoView 的 toView 同一套规则）。
            out.add(new PlaceBucket(b.key(), b.count(), b.firstDay(), b.lastDay(), coverId,
                    cover == null ? null : cover.filterId(),
                    cover == null ? null : cover.filterVersion(),
                    cover == null ? null : cover.filterStrength()));
        }
        return out;
    }

    /**
     * 某地点的游标页：排序与游标谓词与 {@link #page} 完全一致（shot_day DESC, id DESC）。
     *
     * <p>地点筛选：{@code key} 为 {@link #UNKNOWN_KEY} → 匹配 {@code city IS NULL OR TRIM(city) = ''}；
     * 其它 → 匹配 {@code TRIM(city) = key}。谓词与 {@link #placeSummaries} 的归并口径一一对应。</p>
     */
    public List<PhotoRow> placePage(long userId, String key, LocalDate cursorDay, Long cursorId, int size) {
        boolean unknown = UNKNOWN_KEY.equals(key);
        String sql = "SELECT id, shot_day, thumb_key, dev_model, city, width, height, filter_id, filter_version, filter_strength FROM pr_photo "
                + "WHERE user_id = ? AND dup_of IS NULL AND deleted = 0 "
                + (unknown ? "AND (city IS NULL OR TRIM(city) = '') " : "AND TRIM(city) = ? ")
                + (cursorDay == null ? "" : "AND (shot_day < ? OR (shot_day = ? AND id < ?)) ")
                + "ORDER BY shot_day DESC, id DESC LIMIT ?";
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (!unknown) {
            args.add(key);
        }
        if (cursorDay != null) {
            args.add(java.sql.Date.valueOf(cursorDay));
            args.add(java.sql.Date.valueOf(cursorDay));
            args.add(cursorId);
        }
        args.add(size);
        return jdbc.query(sql, MAPPER, args.toArray());
    }

    /**
     * TRIM 后为空（NULL / ''）一律归未知桶；其它用 TRIM 后的原文当 key。
     *
     * <p>空判定必须与 MySQL {@code TRIM(city)} 语义一致：<b>只去 0x20 空格</b>，所以这里只判
     * {@code null} / 空串，<b>不能用 {@code isBlank()}</b> —— 它会把 {@code "\t"} / {@code "\u3000"} 也当成空，
     * 归进未知桶（count 被计入），而明细谓词 {@code TRIM(city) = ''} 并不命中那行，
     * 结果就是列表里的张数比点进去能翻到的多、聚合与明细不等价。</p>
     *
     * @param trimmedCity SQL 侧已经 {@code TRIM(city)} 过的返回值（可空）
     */
    private static String normalizePlaceKey(String trimmedCity) {
        return trimmedCity == null || trimmedCity.isEmpty() ? UNKNOWN_KEY : trimmedCity;
    }

    private static LocalDate toLocalDate(java.sql.Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static LocalDate earlier(LocalDate a, LocalDate b) {
        if (a == null) {
            return b;
        }
        return b == null || a.isBefore(b) ? a : b;
    }

    private static LocalDate later(LocalDate a, LocalDate b) {
        if (a == null) {
            return b;
        }
        return b == null || a.isAfter(b) ? a : b;
    }

    /** 每年张数（时间线跳年用）。 */
    public List<YearCount> years(long userId) {
        return jdbc.query(
                "SELECT YEAR(shot_day) AS y, COUNT(*) AS c FROM pr_photo "
                        + "WHERE user_id = ? AND dup_of IS NULL AND deleted = 0 GROUP BY YEAR(shot_day) ORDER BY y DESC",
                (rs, i) -> new YearCount(rs.getInt("y"), rs.getInt("c")), userId);
    }

    /** 那年今日：同月同日、往年的照片。 */
    public List<PhotoRow> sameDayPastYears(long userId, LocalDate today, int limit) {
        return jdbc.query(
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height, filter_id, filter_version, filter_strength FROM pr_photo "
                        + "WHERE user_id = ? AND dup_of IS NULL AND deleted = 0 "
                        + "AND MONTH(shot_day) = MONTH(?) AND DAY(shot_day) = DAY(?) AND YEAR(shot_day) < YEAR(?) "
                        + "ORDER BY shot_day DESC, id DESC LIMIT ?",
                MAPPER, userId, java.sql.Date.valueOf(today), java.sql.Date.valueOf(today),
                java.sql.Date.valueOf(today), limit);
    }

    /* ---------------- 年度印样册（只读聚合，SPEC 2026-12-25 §二） ---------------- */

    /**
     * 年度印样册的年份分布：只含有照片的年份，倒序（{@code GET /api/yearbook/years}）。
     *
     * <p>与 {@link #years} 同一主集合（{@code user_id = me AND deleted = 0 AND dup_of IS NULL}）：
     * {@code GROUP BY} 天然只产出 {@code count > 0} 的年份，不需要额外 {@code HAVING}。
     * 单独成一个方法而不是直接调 {@link #years}：契约（SPEC 2026-12-25 §一.1）把这条 SQL 写死了，
     * 年度印样改口径时不该连带改动时间线跳年的行为。</p>
     */
    public List<YearCount> yearbookYears(long userId) {
        return jdbc.query(
                "SELECT YEAR(shot_day) AS y, COUNT(*) AS c FROM pr_photo "
                        + "WHERE user_id = ? AND deleted = 0 AND dup_of IS NULL "
                        + "GROUP BY y ORDER BY y DESC",
                (rs, i) -> new YearCount(rs.getInt("y"), rs.getInt("c")), userId);
    }

    /**
     * 某年（区间 {@code [from, to)}，走 {@code idx_pr_photo_alive}）的总览：
     * 张数 / 天数（{@code COUNT(DISTINCT shot_day)}）/ 非空城市去重数 / 最早与最晚 {@code shot_day}。
     *
     * <p>{@code cityCount} 的口径必须与 {@link #yearbookCities} 的 WHERE 一致（{@code city IS NOT NULL
     * AND TRIM(city) <> ''}，TRIM 只去 0x20 空格，与 place 模块同口径），否则「N 个地方」和下面
     * Top3 列表的来源会对不上。</p>
     *
     * <p>无 {@code GROUP BY} 的聚合恒返回 1 行：该年零照片时 {@code photoCount/dayCount/cityCount = 0}、
     * {@code firstDay/lastDay = null}（service 转成省略字段）。</p>
     */
    public YearbookSummary yearbookSummary(long userId, LocalDate from, LocalDate to) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) AS photo_count, COUNT(DISTINCT shot_day) AS day_count, "
                        + "COUNT(DISTINCT CASE WHEN city IS NOT NULL AND TRIM(city) <> '' THEN TRIM(city) END) AS city_count, "
                        + "MIN(shot_day) AS first_day, MAX(shot_day) AS last_day "
                        + "FROM pr_photo WHERE user_id = ? AND deleted = 0 AND dup_of IS NULL "
                        + "AND shot_day >= ? AND shot_day < ?",
                (rs, i) -> new YearbookSummary(
                        rs.getLong("photo_count"),
                        rs.getLong("day_count"),
                        rs.getLong("city_count"),
                        toLocalDate(rs.getDate("first_day")),
                        toLocalDate(rs.getDate("last_day"))),
                userId, java.sql.Date.valueOf(from), java.sql.Date.valueOf(to));
    }

    /**
     * 某年每个月的张数（{@code [from, to)}）。
     *
     * <p><b>只返回有照片的月份</b> —— 没有照片的月份不在结果里，由 service 补 0 并保持 12 格 &#40;SPEC §0.2&#41;。
     * 用日期区间而不是 {@code YEAR(shot_day)} 函数过滤，才能吃到 {@code idx_pr_photo_alive}。</p>
     */
    public List<MonthCount> monthCounts(long userId, LocalDate from, LocalDate to) {
        return jdbc.query(
                "SELECT MONTH(shot_day) AS m, COUNT(*) AS c FROM pr_photo "
                        + "WHERE user_id = ? AND deleted = 0 AND dup_of IS NULL "
                        + "AND shot_day >= ? AND shot_day < ? GROUP BY m ORDER BY m",
                (rs, i) -> new MonthCount(rs.getInt("m"), rs.getLong("c")),
                userId, java.sql.Date.valueOf(from), java.sql.Date.valueOf(to));
    }

    /**
     * 某个月（{@code [from, to)} 通常是该月的 1 日到次月 1 日）的封面：该月最新一张
     * （{@code shot_day DESC, id DESC} 第一条）。
     *
     * <p>排序口径与 {@link #page} / {@link #placePage} 完全一致，「该月最新一张」只有一份定义。
     * 每个月 1 条 SQL（一年最多 12 条固定开销），与 {@link #placeSummaries} 取桶封面的 N+1 取舍同源：
     * 封面的滤镜三列跟着 {@link PhotoRow} 一起带出（可空列用 {@link #nullableInt} 安全读，
     * 原片与 {@code filter_version=0} 不会混）。</p>
     *
     * @return 该月没有任何照片时返回 null
     */
    public PhotoRow monthCover(long userId, LocalDate from, LocalDate to) {
        List<PhotoRow> rows = jdbc.query(
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height, filter_id, filter_version, filter_strength "
                        + "FROM pr_photo WHERE user_id = ? AND deleted = 0 AND dup_of IS NULL "
                        + "AND shot_day >= ? AND shot_day < ? ORDER BY shot_day DESC, id DESC LIMIT 1",
                MAPPER, userId, java.sql.Date.valueOf(from), java.sql.Date.valueOf(to));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 某年城市 Top3：按 {@code TRIM(city)} 分组，排序 {@code count DESC, label ASC}，取前 3 条。
     *
     * <p>空 / 纯空格 city 用 {@code city IS NOT NULL AND TRIM(city) <> ''} 排除（不统计、不出现，
     * 也不归到任何「未知」桶 —— 年度印样没有「未知地点」这一行，SPEC §0.1-5）。
     * {@code TRIM} 只去 0x20 空格，与 place 模块口径一致。{@code label} 就是 TRIM 后的原文，不拆省/市。</p>
     */
    public List<CityBucket> yearbookCities(long userId, LocalDate from, LocalDate to) {
        return jdbc.query(
                "SELECT TRIM(city) AS label, COUNT(*) AS c FROM pr_photo "
                        + "WHERE user_id = ? AND deleted = 0 AND dup_of IS NULL "
                        + "AND shot_day >= ? AND shot_day < ? "
                        + "AND city IS NOT NULL AND TRIM(city) <> '' "
                        + "GROUP BY TRIM(city) ORDER BY c DESC, label ASC LIMIT 3",
                (rs, i) -> new CityBucket(rs.getString("label"), rs.getLong("c")),
                userId, java.sql.Date.valueOf(from), java.sql.Date.valueOf(to));
    }

    /**
     * 某年最常用的冲印风格：非原片行（{@code filter_id IS NOT NULL AND filter_version IS NOT NULL}）
     * 里 {@code (filter_id, filter_version)} 出现次数最多的一组。
     *
     * <p>排序 {@code count DESC, filter_id ASC, filter_version DESC} —— 同数 tie 的定序也写死在 SQL 里，
     * 保证同一份数据每次返回同一组（SPEC §一.2）。取不出（该年全是原片 / 零照片）返回 null。</p>
     */
    public TopFilterRow yearbookTopFilter(long userId, LocalDate from, LocalDate to) {
        List<TopFilterRow> rows = jdbc.query(
                "SELECT filter_id, filter_version, COUNT(*) AS c FROM pr_photo "
                        + "WHERE user_id = ? AND deleted = 0 AND dup_of IS NULL "
                        + "AND shot_day >= ? AND shot_day < ? "
                        + "AND filter_id IS NOT NULL AND filter_version IS NOT NULL "
                        + "GROUP BY filter_id, filter_version "
                        + "ORDER BY c DESC, filter_id ASC, filter_version DESC LIMIT 1",
                (rs, i) -> new TopFilterRow(
                        rs.getString("filter_id"),
                        rs.getInt("filter_version"),
                        rs.getLong("c")),
                userId, java.sql.Date.valueOf(from), java.sql.Date.valueOf(to));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /* ---------------- 那年今日预计算（pr_memory_push 物化，SPEC 2026-12-22 §一.4） ---------------- */

    /**
     * 写/更新某用户某天的预计算行（幂等：唯一键 {@code (user_id, day)}）。
     *
     * <p>为什么用 {@code ON DUPLICATE KEY UPDATE} 而不是「先查再插」：定时 Job、启动补偿、
     * admin 手动触发可能重复/并发跑，靠唯一键兜住；同一天重算只覆盖 {@code photo_ids / years} 两列。</p>
     *
     * <p><b>故意不动 {@code pushed_at}</b>：它是「20:00 系统推送已发过」的标记，
     * 重算回忆内容不代表又推了一次；置成 NOW() 会让推送 Job 误以为今天已推、之后漏推。</p>
     */
    public int upsertMemoryPush(long userId, LocalDate day, String photoIds, String years) {
        return jdbc.update(
                "INSERT INTO pr_memory_push (user_id, day, photo_ids, years) VALUES (?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE photo_ids = VALUES(photo_ids), years = VALUES(years)",
                userId, java.sql.Date.valueOf(day), photoIds, years);
    }

    /** 取某用户某天的预计算行；没有返回 null（= 漏跑，或者那天本来就没有回忆，不写行）。 */
    public MemoryPushRow findMemoryPush(long userId, LocalDate day) {
        List<MemoryPushRow> rows = jdbc.query(
                "SELECT id, user_id, day, photo_ids, years, pushed_at FROM pr_memory_push "
                        + "WHERE user_id = ? AND day = ?",
                (rs, i) -> new MemoryPushRow(
                        rs.getLong("id"),
                        rs.getLong("user_id"),
                        toLocalDate(rs.getDate("day")),
                        rs.getString("photo_ids"),
                        rs.getString("years"),
                        rs.getTimestamp("pushed_at") != null),
                userId, java.sql.Date.valueOf(day));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 预计算的对象：活跃用户（{@code active_flag = 1} 且 {@code last_open >= day - windowDays} 的 00:00）。
     *
     * <p>为什么要筛活跃：全量用户跑一遍同月同日查询是「用户数 × 索引扫描」，而 30 天没打开过的用户
     * 根本不会来看弹窗，算了也没人读。</p>
     *
     * <p>{@code last_open} 是 {@code DATETIME}，阈值给 {@code day-windowDays} 的 00:00
     * （{@code Timestamp} 比较，等于「那一天整天都算」）。</p>
     */
    public List<Long> activeUserIds(LocalDate day, int windowDays) {
        java.time.LocalDateTime threshold = day.minusDays(windowDays).atStartOfDay();
        return jdbc.query(
                "SELECT id FROM pr_user WHERE active_flag = 1 AND last_open >= ? ORDER BY id",
                (rs, i) -> rs.getLong("id"),
                java.sql.Timestamp.valueOf(threshold));
    }

    /**
     * 按 id 集合取照片（物化行读路径用），<b>返回顺序 = 传入 ids 的顺序</b>。
     *
     * <p>为什么不在 SQL 里排序：{@code photo_ids} 的语义就是「预计算时按 {@code shot_day DESC, id DESC}
     * 定好的展示顺序」，而 {@code ORDER BY id IN (...)} 或 {@code FIELD(...)} 重复写一遍排序口径
     * 迟早会和写入侧漂移，所以直接按传入顺序重排。</p>
     *
     * <p>SQL 里过滤掉软删 / 重复残留（{@code deleted = 0 AND dup_of IS NULL}）：被删掉的照片在结果里
     * <b>自然消失</b>，调用方看到结果为空就回落到实时三分支。</p>
     *
     * <p>传入重复 id 只保留一次（首次出现的位置）；空列表直接返回空，不发 SQL。</p>
     */
    public List<PhotoRow> byIds(long userId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<String> marks = new ArrayList<>(ids.size());
        for (int i = 0; i < ids.size(); i++) {
            marks.add("?");
        }
        String sql = "SELECT id, shot_day, thumb_key, dev_model, city, width, height, filter_id, filter_version, filter_strength "
                + "FROM pr_photo WHERE user_id = ? AND id IN (" + String.join(",", marks) + ") "
                + "AND deleted = 0 AND dup_of IS NULL";
        List<Object> args = new ArrayList<>(ids.size() + 1);
        args.add(userId);
        args.addAll(ids);
        List<PhotoRow> rows = jdbc.query(sql, MAPPER, args.toArray());

        Map<Long, PhotoRow> byId = new LinkedHashMap<>();
        for (PhotoRow r : rows) {
            byId.put(r.id(), r);
        }
        List<PhotoRow> ordered = new ArrayList<>(rows.size());
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (Long id : ids) {
            if (id == null || !seen.add(id)) {
                continue;
            }
            PhotoRow row = byId.get(id);
            if (row != null) {
                ordered.add(row);
            }
        }
        return ordered;
    }

    /** 兜底：最近的照片（今天没回忆时，顺延到有照片的日子）。 */
    public List<PhotoRow> latest(long userId, int limit) {
        return jdbc.query(
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height, filter_id, filter_version, filter_strength FROM pr_photo "
                        + "WHERE user_id = ? AND dup_of IS NULL AND deleted = 0 ORDER BY shot_day DESC, id DESC LIMIT ?",
                MAPPER, userId, limit);
    }

    /** 某一天的全部照片（按天看：回忆页/兜底都按天整批给）。 */
    public List<PhotoRow> byDay(long userId, LocalDate day, int limit) {
        return jdbc.query(
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height, filter_id, filter_version, filter_strength FROM pr_photo "
                        + "WHERE user_id = ? AND dup_of IS NULL AND deleted = 0 AND shot_day = ? "
                        + "ORDER BY id DESC LIMIT ?",
                MAPPER, userId, java.sql.Date.valueOf(day), limit);
    }

    /** 最近有照片的那一天（没有照片返回 null）。 */
    public LocalDate latestDay(long userId) {
        return jdbc.query(
                "SELECT MAX(shot_day) AS d FROM pr_photo WHERE user_id = ? AND dup_of IS NULL AND deleted = 0",
                (rs, i) -> {
                    java.sql.Date d = rs.getDate("d");
                    return d == null ? null : d.toLocalDate();
                }, userId).stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /**
     * 删除一张照片（物理删），并做三件配套动作（漏任一件都有后遗症）：
     *
     * <p>① 删掉 pr_photo 行 —— 所有查询自然看不到；
     * <br>② <b>删掉 pr_phash_bucket 的四行</b> —— 桶里留着哈希的话，
     * 用户以后再导入同一张图会被判"重复"直接拒绝（最容易漏的一步）；
     * <br>③ 按天聚合计数减 1 —— 否则时间线头部的"共 N 张"与实际条数对不上。</p>
     *
     * <p>为什么是物理删而不是软删（2026-12-10 实测踩到）：<b>软删会撞唯一索引
     * uk_pr_photo_hash(user_id, file_hash)</b> —— 删掉的行还占着这个哈希，
     * 用户把同一张图重新导入时直接 5000（Duplicate entry）。
     * 第一版没有回收站/恢复入口，留行没有任何收益，所以真删。
     * 将来要做"最近删除"，正确做法是加 partial unique index 或把 hash 移走，
     * 而不是简单把 deleted 置 1（那时记得改索引）。</p>
     *
     * @return 受影响行数：0 表示该照片不存在/不属于该用户
     */
    public int deletePhoto(long userId, long photoId) {
        List<PhotoDao.PhotoRow> rows = jdbc.query(
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height, filter_id, filter_version, filter_strength FROM pr_photo "
                        + "WHERE user_id = ? AND id = ?", MAPPER, userId, photoId);
        if (rows.isEmpty()) {
            return 0;
        }
        PhotoRow row = rows.get(0);

        jdbc.update("DELETE FROM pr_photo WHERE user_id = ? AND id = ?", userId, photoId);
        jdbc.update("DELETE FROM pr_phash_bucket WHERE photo_id = ?", photoId);
        if (row.shotDay() != null) {
            jdbc.update("UPDATE pr_timeline_day SET photo_count = GREATEST(photo_count - 1, 0) "
                    + "WHERE user_id = ? AND day = ?", userId, java.sql.Date.valueOf(row.shotDay()));
        }
        return 1;
    }

    /**
     * 改一张照片的冲印风格滤镜（SPEC 2026-12-22 §一.4；强度见同 SPEC 第 2 批 §0 第 4 条）。
     *
     * <p>只动 {@code filter_id / filter_version / filter_strength} 三列：缩略图字节、{@code file_hash / phash /
     * shot_day / thumb_key / thumb_size} 一个都不碰，也不碰 {@code pr_phash_bucket} /
     * {@code pr_timeline_day}（滤镜不参与去重、计数、排序）。</p>
     *
     * <p>WHERE 里的 {@code user_id = ? AND deleted = 0 AND dup_of IS NULL} 与列表查询的可见性口径
     * 完全一致：别人的照片 / 不存在 / 已删 / 被判重复的残留行都改不到，返回 0 由 service 抛
     * 「照片不存在」。三列一起写：{@code filterId} 传 null 即清成原片（三列同 NULL）；
     * 只改强度（同 id/version）也会走到这里并落库。</p>
     *
     * @return 受影响行数：0 表示该照片不可改（不存在 / 非本人 / 已删 / dup 残留）
     */
    public int updateFilter(long userId, long photoId, String filterId, Integer filterVersion, Integer filterStrength) {
        return jdbc.update(
                "UPDATE pr_photo SET filter_id = ?, filter_version = ?, filter_strength = ? "
                        + "WHERE id = ? AND user_id = ? AND deleted = 0 AND dup_of IS NULL",
                ps -> {
                    ps.setString(1, filterId);
                    if (filterVersion == null) {
                        ps.setNull(2, java.sql.Types.TINYINT);
                    } else {
                        ps.setInt(2, filterVersion);
                    }
                    if (filterStrength == null) {
                        ps.setNull(3, java.sql.Types.TINYINT);
                    } else {
                        ps.setInt(3, filterStrength);
                    }
                    ps.setLong(4, photoId);
                    ps.setLong(5, userId);
                });
    }

    /**
     * 一行照片。{@code filterId/filterVersion/filterStrength} 是冲印风格三列，原片时三个都是 null；
     * {@code filterStrength} 库里的 NULL 表示「存量行 / 未设置」，展示时按 100 输出（在 service 里落）。
     */
    public record PhotoRow(long id, LocalDate shotDay, String thumbKey,
                           String devModel, String city, int width, int height,
                           String filterId, Integer filterVersion, Integer filterStrength) {
    }

    /**
     * 一个地点桶：key 为 {@link #UNKNOWN_KEY} 时表示未知桶；coverPhotoId 是该桶最新一张的 id，
     * coverFilterId/coverFilterVersion/coverFilterStrength 是同一张照片的冲印风格（null = 原片）。
     */
    public record PlaceBucket(String key, int count, LocalDate firstDay, LocalDate lastDay,
                              long coverPhotoId, String coverFilterId, Integer coverFilterVersion,
                              Integer coverFilterStrength) {
    }

    public record YearCount(int year, int count) {
    }

    /**
     * 年度印样册：某年总览（{@code [from, to)} 区间内的张数 / 天数 / 非空城市去重数 /
     * 最早与最晚 {@code shot_day}；该年零照片时 firstDay/lastDay 为 null）。
     */
    public record YearbookSummary(long photoCount, long dayCount, long cityCount,
                                  LocalDate firstDay, LocalDate lastDay) {
    }

    /** 年度印样册：某年某月的张数（只出现在「有照片的月份」）。 */
    public record MonthCount(int month, long count) {
    }

    /**
     * 年度印样册：某年城市 Top3 的一条。{@code label} 是 SQL 侧 {@code TRIM(city)} 的原文
     * （不拆省/市，空 / 纯空格 city 已在 SQL 里排除）。
     */
    public record CityBucket(String label, long count) {
    }

    /**
     * 年度印样册：某年出现次数最多的一组 {@code (filter_id, filter_version)}。
     * {@code filterVersion} 可空列用 {@code getInt} 读（这里 SQL 已保证两列非空）。
     */
    public record TopFilterRow(String filterId, int filterVersion, long count) {
    }

    /**
     * 一行 {@code pr_memory_push}（预计算结果）。
     *
     * <p>{@code photoIds} 是逗号分隔的照片 id（按 {@code shot_day DESC, id DESC} 排好，上限 20）；
     * {@code years} 是涉及年份的升序去重串（如 {@code 2019,2022}）；
     * {@code pushed} 表示 {@code pushed_at} 是否有值（推送 Job 用，读路径不关心）。</p>
     */
    public record MemoryPushRow(long id, long userId, LocalDate day, String photoIds, String years, boolean pushed) {
    }

    public record Candidate(long id, String phash) {
    }
}
