package com.ysj.photorecall.dao;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * 分享（{@code pr_share}）的全部取数（SPEC 2026-12-23 §二.2）。
 *
 * <p>一张照片对外的一条只读链接就是一行：{@code share_key} 是 16 位 base62 的不可枚举 key，
 * {@code revoked = 0 AND expire_at > NOW()} 才算「有效分享」。</p>
 *
 * <p><b>两条口径铁律</b>：</p>
 * <br>① 有效判定<b>只在读取时做</b>（{@link #findActiveByOwnerAndPhoto} 的 {@code expire_at > ?}），
 *        没有定时任务去「过期清理」—— 到点自然查不到；</p>
 * <br>② 撤销是 {@code revoked = 1}（{@link #revoke}），<b>不物理删</b>：
 *        {@code /api/share/mine} 还要把它列出来标「已失效」，浏览次数也保留。</p>
 *
 * <p>写操作只保证「单条 SQL 原子」；多步（删照片联删分享）的事务边界在
 * {@code PhotoService#delete} 的 {@code @Transactional} 上。</p>
 *
 * <p><b>唯一一处加锁</b>：{@link #lockPhoto} 锁照片行，把同一张照片上并发的 create 串行化
 * （否则「一张照片同时只保留 1 条有效分享」这个查+插两步在并发下会漏成 2 条）。</p>
 */
@Repository
@RequiredArgsConstructor
public class ShareDao {

    private final JdbcTemplate jdbc;

    /** 一行分享。{@code revoked} 读成 boolean；{@code expireAt / createTime} 用 {@link LocalDateTime}。 */
    public record ShareRow(long id, String shareKey, long photoId, long ownerId, String caption,
                           LocalDateTime expireAt, boolean revoked, int viewCount,
                           LocalDateTime createTime) {
    }

    private static final String COLUMNS =
            "id, share_key, photo_id, owner_id, caption, expire_at, revoked, view_count, create_time";

    public static final RowMapper<ShareRow> MAPPER = (rs, i) -> new ShareRow(
            rs.getLong("id"),
            rs.getString("share_key"),
            rs.getLong("photo_id"),
            rs.getLong("owner_id"),
            rs.getString("caption"),
            toLocalDateTime(rs.getTimestamp("expire_at")),
            rs.getBoolean("revoked"),
            rs.getInt("view_count"),
            toLocalDateTime(rs.getTimestamp("create_time")));

    /** {@code DATETIME} 列 → {@link LocalDateTime}；列为 NULL 时给 null（不抛 NPE）。 */
    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    /* ======================= 并发串行化（行锁） ======================= */

    /**
     * 锁住某张照片的 {@code pr_photo} 行（{@code SELECT id FROM pr_photo WHERE id = ? FOR UPDATE}）。
     *
     * <p><b>为什么需要</b>：「同一张照片同时只保留 1 条有效分享」这条口径（SPEC §0.1-6）只能靠
     * 「先 {@link #findActiveByOwnerAndPhoto} 查、再 {@link #insertShare} 插」两步表达，
     * {@code @Transactional} 只保证单条 SQL 原子；两个并发 {@code POST /api/share} 会各自查不到
     * 有效行、各自用不同 key 插一条，结果同一张照片留下 <b>2 条有效分享</b>（撤销其中一条，
     * 另一条 key 仍然能打开那张照片）。表结构里没有也无法表达「(owner_id, photo_id) 的有效行唯一」
     * 约束（MySQL 无 partial index），所以用行锁把同一张照片的 create 串行化。</p>
     *
     * <p><b>必须在事务里调用</b>（锁随事务提交 / 回滚释放，异常路径也自动释放）；只锁一行、
     * 且全链路只有这一处加锁，不存在交叉加锁的死锁面。照片行不存在时锁不到任何行（空结果，不报错）——
     * 存在性判定仍由 service 里的取数负责。</p>
     */
    public void lockPhoto(long photoId) {
        jdbc.queryForList("SELECT id FROM pr_photo WHERE id = ? FOR UPDATE", Long.class, photoId);
    }

    /**
     * 新建一条分享，返回自增 id。
     *
     * <p>{@code share_key} 撞唯一索引 {@code uk_pr_share_key} 时 {@code DuplicateKeyException}
     * <b>原样抛给 service</b> —— 由它换一个 key 重试（SPEC §二.3：放宽到 30 次）。
     * {@code caption} 允许为 null（卡片 / 只读页不显示文案行）。</p>
     *
     * <p>{@code expire_at} 由调用方给（{@code now + 7 天}），{@code revoked / view_count /
     * create_time} 走表默认值（0 / 0 / CURRENT_TIMESTAMP）。</p>
     */
    public long insertShare(String shareKey, long photoId, long ownerId, String caption, LocalDateTime expireAt) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO pr_share (share_key, photo_id, owner_id, caption, expire_at) VALUES (?,?,?,?,?)",
                    new String[]{"id"});
            ps.setString(1, shareKey);
            ps.setLong(2, photoId);
            ps.setLong(3, ownerId);
            ps.setString(4, caption);
            ps.setTimestamp(5, Timestamp.valueOf(expireAt));
            return ps;
        }, kh);
        Number key = kh.getKey();
        if (key == null) {
            throw new IllegalStateException("pr_share 插入失败");
        }
        return key.longValue();
    }

    /**
     * 取「我在这张照片上的有效分享」（{@code revoked = 0 AND expire_at > ?}，按 id DESC 取一条）。
     *
     * <p>这就是「一张照片同时只保留 1 条有效分享」的唯一判据（SPEC §0.1-6）：
     * 查到 → 复用同一条（只更新 caption、{@code expire_at} 不变）；查不到（首次 / 已撤销 / 已过期）
     * → 新建（新 key）。所以「撤销或过期后重新分享 = 新 key」是这条 SQL 的自然结果。</p>
     *
     * @param now 调用方的 {@code LocalDateTime.now()}（与写入的 expire_at 同一时区口径）
     */
    public ShareRow findActiveByOwnerAndPhoto(long ownerId, long photoId, LocalDateTime now) {
        List<ShareRow> rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM pr_share "
                        + "WHERE owner_id = ? AND photo_id = ? AND revoked = 0 AND expire_at > ? "
                        + "ORDER BY id DESC LIMIT 1",
                MAPPER, ownerId, photoId, Timestamp.valueOf(now));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 按 key 取一行（<b>不判有效</b>：撤销 / 过期是 service 的事，{@link ShareRow#revoked()} 与
     * {@link ShareRow#expireAt()} 都原样给出）。
     *
     * <p>{@code uk_pr_share_key} 保证最多一行；查不到返回 null（= 链接不存在 → 同一句「已失效」）。</p>
     */
    public ShareRow findByKey(String shareKey) {
        List<ShareRow> rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM pr_share WHERE share_key = ?", MAPPER, shareKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** key 是否已被占用（生成时先查重，唯一索引 {@code uk_pr_share_key} 再兜底）。 */
    public boolean existsKey(String key) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM pr_share WHERE share_key = ?", Integer.class, key);
        return c != null && c > 0;
    }

    /**
     * 改 caption（<b>允许改成 null</b> = 清空文案，SPEC §0.1-6）。
     *
     * <p>复用有效分享时只动这一列：{@code expire_at / view_count / revoked} 一个都不碰。</p>
     */
    public int updateCaption(long id, String caption) {
        return jdbc.update("UPDATE pr_share SET caption = ? WHERE id = ?", caption, id);
    }

    /** 只读页打开计数 +1（{@code /thumb} 不计，前端一次打开展示一次）。 */
    public int incrementViewCount(long id) {
        return jdbc.update("UPDATE pr_share SET view_count = view_count + 1 WHERE id = ?", id);
    }

    /** 撤销：置 {@code revoked = 1}（不物理删，保留计数；重复撤销幂等成功）。 */
    public int revoke(long id) {
        return jdbc.update("UPDATE pr_share SET revoked = 1 WHERE id = ?", id);
    }

    /**
     * 「我的分享」：{@code ORDER BY id DESC LIMIT ?}。
     *
     * <p><b>不过滤 revoked / 过期</b>（SPEC §0.1-9）—— 已失效的行也要列出来，
     * 「是否有效」由 service 算成 {@code active} 字段交给前端显示「已失效」。</p>
     */
    public List<ShareRow> listByOwner(long ownerId, int limit) {
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM pr_share WHERE owner_id = ? ORDER BY id DESC LIMIT ?",
                MAPPER, ownerId, limit);
    }

    /**
     * 删掉某张照片的所有分享行（含已撤销 / 已过期的历史行）。
     *
     * <p>由 {@code PhotoService#delete} 在<b>同一个事务</b>里调用（SPEC §0.1-10）：不删的话
     * 「我的分享」会指向已删照片，公开链接还可能拿不到图（照片行没了 → 404 / 已失效）。</p>
     */
    public int deleteByPhotoId(long photoId) {
        return jdbc.update("DELETE FROM pr_share WHERE photo_id = ?", photoId);
    }
}
