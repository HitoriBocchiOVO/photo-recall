package com.ysj.photorecall.dao;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * 家庭共享相册的全部取数（家庭 / 成员 / 相册 / 相册照片关联）。
 *
 * <p>四张表（SPEC 2026-12-23b §0.2）：{@code pr_family}（谁和谁是一家人）、
 * {@code pr_family_member}（成员 + 角色）、{@code pr_album}（家庭下的共享相册）、
 * {@code pr_album_photo}（挑进相册的关联）。</p>
 *
 * <p><b>可见性铁律</b>：一张照片能被人看到，当且仅当 ① 我是照片所有者，或
 * ② 我是某家庭成员且该照片被放进这个家庭的某个共享相册（{@code pr_album_photo} 有关联）。
 * 这条口径在本类里只落成两处 SQL：{@link #canViewPhoto}（缩略图授权）
 * 与 {@link #albumPhotosPage}（相册时间线，先按 album 定位到家庭再靠成员关系放行）。</p>
 *
 * <p>这里的写操作只保证「单条 SQL 原子」；<b>多步删除（解散家庭、删相册、删照片联动）
 * 的事务边界在 {@code FamilyService} / {@code PhotoService} 上（{@code @Transactional}）</b>，
 * 不要在本类里假设有事务。</p>
 */
@Repository
@RequiredArgsConstructor
public class FamilyDao {

    private final JdbcTemplate jdbc;

    /* ======================= 并发串行化（行锁） ======================= */

    /**
     * 锁住「我」这条 {@code pr_user} 行（{@code SELECT ... FOR UPDATE}）。
     *
     * <p><b>为什么需要</b>：「一个用户同时只属于 1 个家庭」在 {@code pr_family_member} 上
     * 唯一索引只能约束「同一家庭内不重复」，约束不到「一个 user 只出现在一张 member 表」。
     * 创建 / 加入前先锁住自己的 {@code pr_user} 行，同一个用户的 create 与 join 就被串行化，
     * 归属预查 + 插成员行之间不再有并发窗口。</p>
     *
     * <p><b>必须在事务里调用</b>（锁随事务结束释放）；行锁顺序固定为
     * <b>先 {@link #lockUser} 再 {@link #lockFamily}</b>，避免两个用户交叉加锁造成死锁。</p>
     */
    public void lockUser(long userId) {
        jdbc.queryForList("SELECT id FROM pr_user WHERE id = ? FOR UPDATE", Long.class, userId);
    }

    /**
     * 锁住某个家庭行（{@code SELECT ... FOR UPDATE}）。
     *
     * <p>加入家庭时用它把「成员数 &lt; 20 判定 + 插成员行」串行化，
     * 否则两个人同时加入可以一起通过 {@code countMembers} 判定、把 20 人上限突破到 21。</p>
     *
     * <p>加锁顺序与 {@link #lockUser} 一致：<b>先 lockUser 再 lockFamily</b>。</p>
     */
    public void lockFamily(long familyId) {
        jdbc.queryForList("SELECT id FROM pr_family WHERE id = ? FOR UPDATE", Long.class, familyId);
    }

    /* ======================= 家庭 ======================= */

    /**
     * 我属于哪个家庭（一个用户同时只能属于 1 个家庭，所以 {@code LIMIT 1} 就是全部）。
     *
     * <p>创建 / 加入 / 退出的「我是否已在某个家庭里」判断都走这一条。</p>
     */
    public OptionalLong findFamilyIdByMember(long userId) {
        List<Long> rows = jdbc.query(
                "SELECT family_id FROM pr_family_member WHERE user_id = ? ORDER BY id LIMIT 1",
                (rs, i) -> rs.getLong("family_id"), userId);
        return rows.isEmpty() ? OptionalLong.empty() : OptionalLong.of(rows.get(0));
    }

    /** 邀请码查家庭（加入时用；查不到 = 邀请码无效）。 */
    public Optional<FamilyRow> findFamilyByInviteCode(String code) {
        return one(jdbc.query(
                "SELECT id, owner_id, name, invite_code FROM pr_family WHERE invite_code = ?",
                FAMILY_MAPPER, code));
    }

    public Optional<FamilyRow> findFamilyById(long id) {
        return one(jdbc.query(
                "SELECT id, owner_id, name, invite_code FROM pr_family WHERE id = ?",
                FAMILY_MAPPER, id));
    }

    /** 按创建者查家庭（{@code uk_pr_family_owner} 兜底时用来分辨「重复的是 owner 还是邀请码」）。 */
    public Optional<FamilyRow> findFamilyByOwner(long ownerId) {
        return one(jdbc.query(
                "SELECT id, owner_id, name, invite_code FROM pr_family WHERE owner_id = ?",
                FAMILY_MAPPER, ownerId));
    }

    /**
     * 建家庭，返回自增 id。
     *
     * <p>并发 / 撞码由唯一索引兜底，异常（{@link DuplicateKeyException}）<b>原样抛给 service</b>：
     * {@code uk_pr_family_owner} → 「你已经在一个家庭里了」；
     * {@code uk_pr_family_invite} → 重生成邀请码再试。</p>
     */
    public long insertFamily(long ownerId, String name, String inviteCode) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO pr_family (owner_id, name, invite_code) VALUES (?,?,?)",
                    new String[]{"id"});
            ps.setLong(1, ownerId);
            ps.setString(2, name);
            ps.setString(3, inviteCode);
            return ps;
        }, kh);
        Number key = kh.getKey();
        if (key == null) {
            throw new IllegalStateException("pr_family 插入失败");
        }
        return key.longValue();
    }

    /** 轮换邀请码（旧码立即失效：只有一列，覆盖即失效）。 */
    public void updateInviteCode(long familyId, String code) {
        jdbc.update("UPDATE pr_family SET invite_code = ? WHERE id = ?", code, familyId);
    }

    /** 我是不是这个家庭的创建者（OWNER 判定以 {@code pr_family.owner_id} 为准，不信 member 行）。 */
    public boolean isFamilyOwner(long familyId, long userId) {
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pr_family WHERE id = ? AND owner_id = ?",
                Integer.class, familyId, userId);
        return c != null && c > 0;
    }

    /* ======================= 家庭成员 ======================= */

    /** 加成员（OWNER 建家庭时 / 邀请码加入时都走这里）。 */
    public void insertMember(long familyId, long userId, String role) {
        jdbc.update("INSERT INTO pr_family_member (family_id, user_id, role) VALUES (?,?,?)",
                familyId, userId, role);
    }

    /** 成员数（含 OWNER；上限 20 人用它判）。 */
    public int countMembers(long familyId) {
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pr_family_member WHERE family_id = ?",
                Integer.class, familyId);
        return c == null ? 0 : c;
    }

    /**
     * 成员列表：OWNER 在前，其余按加入时间（member 行 {@code id}）升序。
     *
     * <p>JOIN {@code pr_user} 取 {@code nickname / username}：展示名的最终口径
     * （{@code 用户{id}} 兜底）在 service 的 {@code displayName} 里落一次，
     * 这里只把原值带回去。</p>
     */
    public List<MemberRow> listMembers(long familyId) {
        return jdbc.query(
                "SELECT m.user_id, m.role, m.create_time, u.nickname, u.username "
                        + "FROM pr_family_member m LEFT JOIN pr_user u ON u.id = m.user_id "
                        + "WHERE m.family_id = ? "
                        + "ORDER BY (m.role = 'OWNER') DESC, m.id ASC",
                (rs, i) -> new MemberRow(
                        rs.getLong("user_id"),
                        rs.getString("role"),
                        toLocalDate(rs.getDate("create_time")),
                        rs.getString("nickname"),
                        rs.getString("username")),
                familyId);
    }

    /** 删某个成员（退出家庭 / OWNER 移除成员都走这里）。返回受影响行数（0 = 本来就不在）。 */
    public int deleteMember(long familyId, long userId) {
        return jdbc.update("DELETE FROM pr_family_member WHERE family_id = ? AND user_id = ?",
                familyId, userId);
    }

    /**
     * 删掉某个成员的照片在<b>这个家庭所有相册</b>里的关联（SPEC §0.1-14 / §0.1-15，PM 2026-12-23c 裁决）。
     *
     * <p>退出家庭 / 被 OWNER 移除时调用：<b>相册本身与其他人的照片保留</b>，
     * 只把 {@code p.user_id = 该成员} 的 {@code pr_album_photo} 行清掉，
     * 这样相册张数 / 封面 / 时间线天然一致（不必在每条查询 SQL 里再加「作者仍是成员」判断）。
     * 该成员重新加入后需要重新往相册加照片（不做自动恢复）。{@code pr_photo} 一行不动。</p>
     *
     * <p>事务边界在 service（{@code @Transactional}）上，与 {@link #deleteMember} 同成败。</p>
     *
     * @return 删掉的关联行数
     */
    public int deleteMemberAlbumPhotos(long familyId, long userId) {
        return jdbc.update(
                "DELETE ap FROM pr_album_photo ap "
                        + "JOIN pr_album a ON a.id = ap.album_id "
                        + "JOIN pr_photo p ON p.id = ap.photo_id "
                        + "WHERE a.family_id = ? AND p.user_id = ?",
                familyId, userId);
    }

    /**
     * 解散家庭：按「关联 → 相册 → 成员 → 家庭」的顺序全删，<b>照片行（pr_photo）一行不动</b>
     * （照片回归私人）。
     *
     * <p>四步必须同成败，事务边界在 service（{@code @Transactional}）上；这里只按顺序执行。
     * 先删 {@code pr_album_photo} 是因为它靠 album 定位到家庭，
     * 相册删了之后就再也找不到这些关联行了（会留孤儿）。</p>
     */
    public void deleteFamilyCascade(long familyId) {
        jdbc.update("DELETE ap FROM pr_album_photo ap JOIN pr_album a ON a.id = ap.album_id "
                + "WHERE a.family_id = ?", familyId);
        jdbc.update("DELETE FROM pr_album WHERE family_id = ?", familyId);
        jdbc.update("DELETE FROM pr_family_member WHERE family_id = ?", familyId);
        jdbc.update("DELETE FROM pr_family WHERE id = ?", familyId);
    }

    /* ======================= 相册 ======================= */

    public Optional<AlbumRow> findAlbum(long albumId) {
        return one(jdbc.query(
                "SELECT id, family_id, name, created_by FROM pr_album WHERE id = ?",
                ALBUM_MAPPER, albumId));
    }

    /**
     * 建相册，返回自增 id。
     *
     * <p>同家庭重名由 {@code uk_pr_album_family_name} 兜底，{@link DuplicateKeyException}
     * <b>原样抛给 service</b>（转「同一家庭里已经有一个同名相册」）。</p>
     */
    public long insertAlbum(long familyId, String name, long createdBy) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO pr_album (family_id, name, created_by) VALUES (?,?,?)",
                    new String[]{"id"});
            ps.setLong(1, familyId);
            ps.setString(2, name);
            ps.setLong(3, createdBy);
            return ps;
        }, kh);
        Number key = kh.getKey();
        if (key == null) {
            throw new IllegalStateException("pr_album 插入失败");
        }
        return key.longValue();
    }

    /** 家庭里的相册列表，{@code id DESC}（新建在前）。 */
    public List<AlbumListRow> listAlbums(long familyId) {
        return jdbc.query(
                "SELECT id, family_id, name, created_by, create_time FROM pr_album "
                        + "WHERE family_id = ? ORDER BY id DESC",
                (rs, i) -> new AlbumListRow(
                        rs.getLong("id"),
                        rs.getLong("family_id"),
                        rs.getString("name"),
                        rs.getLong("created_by"),
                        toLocalDate(rs.getDate("create_time"))),
                familyId);
    }

    /**
     * 删相册：先删它的全部关联，再删相册本身（<b>照片行不动</b>）。
     *
     * <p>两步必须同成败 —— 事务边界在 service（{@code @Transactional}）上。</p>
     */
    public void deleteAlbum(long albumId) {
        jdbc.update("DELETE FROM pr_album_photo WHERE album_id = ?", albumId);
        jdbc.update("DELETE FROM pr_album WHERE id = ?", albumId);
    }

    /** 相册里「还活着」的照片张数（{@code deleted=0 AND dup_of IS NULL}）。 */
    public int albumPhotoCount(long albumId) {
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pr_album_photo ap "
                        + "JOIN pr_photo p ON p.id = ap.photo_id AND p.deleted = 0 AND p.dup_of IS NULL "
                        + "WHERE ap.album_id = ?",
                Integer.class, albumId);
        return c == null ? 0 : c;
    }

    /**
     * 相册封面 = 相册内 {@code shot_day DESC, id DESC} 的第一张（空相册返回 null）。
     *
     * <p>排序口径与 {@link #albumPhotosPage} 完全一致（同一套 {@code ORDER BY}），
     * 否则列表页的封面可能不是点进去看到的第一张。</p>
     */
    public PhotoDao.PhotoRow albumCover(long albumId) {
        List<PhotoDao.PhotoRow> rows = jdbc.query(
                "SELECT " + PHOTO_COLS
                        + " FROM pr_album_photo ap "
                        + "JOIN pr_photo p ON p.id = ap.photo_id AND p.deleted = 0 AND p.dup_of IS NULL "
                        + "WHERE ap.album_id = ? ORDER BY p.shot_day DESC, p.id DESC LIMIT 1",
                PhotoDao.MAPPER, albumId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /* ======================= 相册 ↔ 照片关联 ======================= */

    /**
     * 往相册里加一张照片（<b>只 INSERT，不再自己先查一次</b>）。
     *
     * <p><b>为什么不在本方法里「先查后插」</b>：一次最多 200 张，逐张查 + 插就是 400 条往返，
     * 全在一个事务里会把持锁时间放大。调用方（{@code FamilyService.addPhotos}）先用
     * {@link #photoIdsInAlbum} 一次取出「已在相册里」的集合，只对<b>差集</b>调用本方法
     * （CR M-4）。</p>
     *
     * <p><b>为什么是「INSERT + 唯一键兜底」而不是 {@code INSERT IGNORE} 看 affected</b>：
     * {@code INSERT IGNORE} 在 MySQL 驱动（默认 {@code useAffectedRows=false}）下返回 0 / 1 的口径
     * 依赖服务器实现，判「这次到底加没加进去」不稳；这里正常 INSERT，并发撞唯一键
     * （{@code uk_pr_album_photo}）时回落到 «已在相册里»。对外语义就是 SPEC 说的
     * 「已在相册里的跳过（幂等）」。</p>
     *
     * @return true = 这次真的新加进去了；false = 并发下已经在相册里（唯一键撞车，被跳过）
     */
    public boolean insertAlbumPhoto(long albumId, long photoId, long addedBy) {
        try {
            jdbc.update("INSERT INTO pr_album_photo (album_id, photo_id, added_by) VALUES (?,?,?)",
                    albumId, photoId, addedBy);
            return true;
        } catch (DuplicateKeyException e) {
            // 并发下同一张被两个请求同时加：唯一键 uk_pr_album_photo 兜底，按「已在相册里」处理
            return false;
        }
    }

    /**
     * 相册里<b>已有</b>的全部 {@code photo_id}（一次取回，供批量「加照片」算差集用）。
     *
     * <p>不带「照片还活着」的过滤：这里要的只是「这条关联已经存在」，
     * 让调用方跳过重复插入（幂等），新加的照片由 {@code PhotoDao#byIds} 单独校验。</p>
     */
    public Set<Long> photoIdsInAlbum(long albumId) {
        return new HashSet<>(jdbc.query(
                "SELECT photo_id FROM pr_album_photo WHERE album_id = ?",
                (rs, i) -> rs.getLong("photo_id"), albumId));
    }

    /** 这张照片在不在这个相册里。 */
    public boolean existsAlbumPhoto(long albumId, long photoId) {
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pr_album_photo WHERE album_id = ? AND photo_id = ?",
                Integer.class, albumId, photoId);
        return c != null && c > 0;
    }

    /** 从相册里移除一张照片（<b>只删关联，不删原图</b>）。返回受影响行数（0 = 本来就不在相册里）。 */
    public int deleteAlbumPhoto(long albumId, long photoId) {
        return jdbc.update("DELETE FROM pr_album_photo WHERE album_id = ? AND photo_id = ?",
                albumId, photoId);
    }

    /**
     * 删照片联动：删掉这张照片在<b>所有</b>相册里的关联（SPEC §0.1-18）。
     *
     * <p>不删的话相册里会残留指向已删照片的关联：相册时间线少了那一张、但 count 还算着它。
     * 由 {@code PhotoService.delete} 在同一事务里调用。</p>
     *
     * @return 删掉的关联行数
     */
    public int deleteAlbumPhotoByPhotoId(long photoId) {
        return jdbc.update("DELETE FROM pr_album_photo WHERE photo_id = ?", photoId);
    }

    /**
     * 相册时间线一页：{@code shot_day DESC, id DESC} 游标分页，含作者（ownerId / ownerName）。
     *
     * <p>SQL 口径照 SPEC §一.12：{@code ap JOIN p}（只要 {@code deleted=0 AND dup_of IS NULL} 的照片）
     * {@code JOIN u}；{@code owner_name} 直接按 §0.3 的展示名规则在 SQL 里算
     * （{@code nickname → username → 用户{id}}）。</p>
     *
     * <p>{@code LIMIT ?} 由调用方传 {@code size + 1}，用来判 hasMore（与 {@code /api/timeline} 同一写法）。</p>
     *
     * @param cursorDay 游标日（第一页传 null）
     * @param cursorId  游标 id（第一页传 null）
     */
    public List<AlbumPhotoRow> albumPhotosPage(long albumId, LocalDate cursorDay, Long cursorId, int size) {
        String sql = "SELECT " + PHOTO_COLS + ", "
                + "p.user_id AS owner_id, "
                + "CASE WHEN TRIM(IFNULL(u.nickname, '')) <> '' THEN u.nickname "
                + "WHEN TRIM(IFNULL(u.username, '')) <> '' THEN u.username "
                + "ELSE CONCAT('用户', u.id) END AS owner_name "
                + "FROM pr_album_photo ap "
                + "JOIN pr_photo p ON p.id = ap.photo_id AND p.deleted = 0 AND p.dup_of IS NULL "
                + "JOIN pr_user u ON u.id = p.user_id "
                + "WHERE ap.album_id = ? "
                + (cursorDay == null ? "" : "AND (p.shot_day < ? OR (p.shot_day = ? AND p.id < ?)) ")
                + "ORDER BY p.shot_day DESC, p.id DESC LIMIT ?";
        List<Object> args = new ArrayList<>();
        args.add(albumId);
        if (cursorDay != null) {
            args.add(java.sql.Date.valueOf(cursorDay));
            args.add(java.sql.Date.valueOf(cursorDay));
            args.add(cursorId);
        }
        args.add(size);
        return jdbc.query(sql, ALBUM_PHOTO_MAPPER, args.toArray());
    }

    /* ======================= 可见性 / 展示名 ======================= */

    /**
     * 我能不能看这张照片的缩略图（**别人的**照片的唯一放行口径）。
     *
     * <p>「我是某家庭成员 **且** 这张照片被放进了这个家庭的某个共享相册」，同时照片本身得是
     * 「活的」（{@code deleted=0 AND dup_of IS NULL}）。退出家庭 / 移除相册关联后
     * 这条 SQL 立刻查不到行 → 缩略图回到 404。</p>
     *
     * <p>照片所有者本人不走这条（{@code PhotoService.thumb} 先用原有的 {@code findById} 查自己的）。</p>
     */
    public boolean canViewPhoto(long userId, long photoId) {
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pr_album_photo ap "
                        + "JOIN pr_album a ON a.id = ap.album_id "
                        + "JOIN pr_family_member m ON m.family_id = a.family_id "
                        + "JOIN pr_photo p ON p.id = ap.photo_id AND p.deleted = 0 AND p.dup_of IS NULL "
                        + "WHERE ap.photo_id = ? AND m.user_id = ?",
                Integer.class, photoId, userId);
        return c != null && c > 0;
    }

    /**
     * 用户的展示名（{@code nickname → username → 用户{id}}）；用户行不存在返回 null。
     *
     * <p>与 {@link #albumPhotosPage} 里那段 {@code CASE WHEN} 是同一口径，
     * 只是这里在 Java 里落（相册列表 / 成员列表 / 家庭名要用，量级很小）。</p>
     */
    public String findDisplayName(long userId) {
        List<String> rows = jdbc.query(
                "SELECT CASE WHEN TRIM(IFNULL(nickname, '')) <> '' THEN nickname "
                        + "WHEN TRIM(IFNULL(username, '')) <> '' THEN username "
                        + "ELSE CONCAT('用户', id) END AS name FROM pr_user WHERE id = ?",
                (rs, i) -> rs.getString("name"), userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 照片的所有者（{@code pr_photo.user_id}）；照片行不存在返回空。
     *
     * <p>只用于「从相册移除照片」的权限判断（照片所有者本人也可以移除）：
     * 那里<b>不该</b>按可见性过滤，否则「已经被删掉的照片」会被误判成没有权限。</p>
     */
    public OptionalLong findPhotoOwnerId(long photoId) {
        List<Long> rows = jdbc.query(
                "SELECT user_id FROM pr_photo WHERE id = ?",
                (rs, i) -> rs.getLong("user_id"), photoId);
        return rows.isEmpty() ? OptionalLong.empty() : OptionalLong.of(rows.get(0));
    }

    /* ======================= 行 / 映射 ======================= */

    /** 照片列的公共清单：与 {@link PhotoDao#MAPPER} 读的列名一一对应（表别名 {@code p}）。 */
    private static final String PHOTO_COLS =
            "p.id, p.shot_day, p.thumb_key, p.dev_model, p.city, "
                    + "p.width, p.height, p.filter_id, p.filter_version, p.filter_strength";

    public record FamilyRow(long id, long ownerId, String name, String inviteCode) {
    }

    /**
     * 一行家庭成员。
     *
     * <p>{@code nickname / username} 是 {@code pr_user} 的原值（可能为 null / 空白），
     * 展示名在 service 里按 {@code nickname → username → 用户{id}} 归一。</p>
     */
    public record MemberRow(long userId, String role, LocalDate createdAt, String nickname, String username) {
    }

    public record AlbumRow(long id, long familyId, String name, long createdBy) {
    }

    public record AlbumListRow(long id, long familyId, String name, long createdBy, LocalDate createdAt) {
    }

    /** 相册时间线的一行：照片本身的 9 列 + 作者（ownerId / ownerName）。 */
    public record AlbumPhotoRow(PhotoDao.PhotoRow photo, long ownerId, String ownerName) {
    }

    private static final RowMapper<FamilyRow> FAMILY_MAPPER = (rs, i) -> new FamilyRow(
            rs.getLong("id"),
            rs.getLong("owner_id"),
            rs.getString("name"),
            rs.getString("invite_code"));

    private static final RowMapper<AlbumRow> ALBUM_MAPPER = (rs, i) -> new AlbumRow(
            rs.getLong("id"),
            rs.getLong("family_id"),
            rs.getString("name"),
            rs.getLong("created_by"));

    private static final RowMapper<AlbumPhotoRow> ALBUM_PHOTO_MAPPER = (rs, i) -> new AlbumPhotoRow(
            PhotoDao.MAPPER.mapRow(rs, i),
            rs.getLong("owner_id"),
            rs.getString("owner_name"));

    private static <T> Optional<T> one(List<T> rows) {
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private static LocalDate toLocalDate(java.sql.Date d) {
        return d == null ? null : d.toLocalDate();
    }
}
