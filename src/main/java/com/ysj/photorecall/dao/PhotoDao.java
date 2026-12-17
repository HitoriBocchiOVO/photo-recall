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
            rs.getInt("height"));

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

    /** 插入照片并返回 id；同时写四个 pHash 桶和一个按天聚合。 */
    public long insert(long userId, String fileHash, String phash, LocalDate shotDay,
                       String thumbKey, int thumbSize, int width, int height,
                       String devModel, String city) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO pr_photo (user_id, file_hash, phash, shot_day, shot_time, tz_offset, "
                            + "width, height, thumb_key, thumb_size, dev_model, city) "
                            + "VALUES (?,?,?,?,?,480,?,?,?,?,?,?)",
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
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height "
                        + "FROM pr_photo WHERE user_id = ? AND id = ? AND deleted = 0", MAPPER, userId, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 时间线游标页：shot_day desc, id desc。 */
    public List<PhotoRow> page(long userId, LocalDate cursorDay, Long cursorId, int size) {
        String sql = "SELECT id, shot_day, thumb_key, dev_model, city, width, height FROM pr_photo "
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
                        0L),
                userId);

        // NULL 组与空串组（TRIM 后为 ''）合并成同一条未知桶（LinkedHashMap 只为保持稳定顺序，最终排序在 service 里做）
        Map<String, PlaceBucket> merged = new LinkedHashMap<>();
        for (PlaceBucket b : raw) {
            merged.merge(b.key(), b, (a, c) -> new PlaceBucket(a.key(), a.count() + c.count(),
                    earlier(a.firstDay(), c.firstDay()), later(a.lastDay(), c.lastDay()), 0L));
        }

        List<PlaceBucket> out = new ArrayList<>(merged.size());
        for (PlaceBucket b : merged.values()) {
            List<PhotoRow> newest = placePage(userId, b.key(), null, null, 1);
            long coverId = newest.isEmpty() ? 0L : newest.get(0).id();
            out.add(new PlaceBucket(b.key(), b.count(), b.firstDay(), b.lastDay(), coverId));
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
        String sql = "SELECT id, shot_day, thumb_key, dev_model, city, width, height FROM pr_photo "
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
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height FROM pr_photo "
                        + "WHERE user_id = ? AND dup_of IS NULL AND deleted = 0 "
                        + "AND MONTH(shot_day) = MONTH(?) AND DAY(shot_day) = DAY(?) AND YEAR(shot_day) < YEAR(?) "
                        + "ORDER BY shot_day DESC, id DESC LIMIT ?",
                MAPPER, userId, java.sql.Date.valueOf(today), java.sql.Date.valueOf(today),
                java.sql.Date.valueOf(today), limit);
    }

    /** 兜底：最近的照片（今天没回忆时，顺延到有照片的日子）。 */
    public List<PhotoRow> latest(long userId, int limit) {
        return jdbc.query(
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height FROM pr_photo "
                        + "WHERE user_id = ? AND dup_of IS NULL AND deleted = 0 ORDER BY shot_day DESC, id DESC LIMIT ?",
                MAPPER, userId, limit);
    }

    /** 某一天的全部照片（按天看：回忆页/兜底都按天整批给）。 */
    public List<PhotoRow> byDay(long userId, LocalDate day, int limit) {
        return jdbc.query(
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height FROM pr_photo "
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
                "SELECT id, shot_day, thumb_key, dev_model, city, width, height FROM pr_photo "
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

    public record PhotoRow(long id, LocalDate shotDay, String thumbKey,
                           String devModel, String city, int width, int height) {
    }

    /** 一个地点桶：key 为 {@link #UNKNOWN_KEY} 时表示未知桶；coverPhotoId 是该桶最新一张的 id。 */
    public record PlaceBucket(String key, int count, LocalDate firstDay, LocalDate lastDay, long coverPhotoId) {
    }

    public record YearCount(int year, int count) {
    }

    public record Candidate(long id, String phash) {
    }
}
