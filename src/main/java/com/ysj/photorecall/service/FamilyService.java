package com.ysj.photorecall.service;

import com.ysj.photorecall.common.BizException;
import com.ysj.photorecall.dao.FamilyDao;
import com.ysj.photorecall.dao.PhotoDao;
import com.ysj.photorecall.dao.UserDao;
import com.ysj.photorecall.dto.FamilyDtos;
import com.ysj.photorecall.dto.PhotoDtos;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 家庭共享相册：家庭组（创建 / 邀请码加入 / 退出 / 解散 / 轮换邀请码 / 移除成员）
 * + 共享相册（列表 / 新建 / 删除 / 挑照片 / 移除照片 / 相册时间线）。
 *
 * <p><b>口径（SPEC 2026-12-23b，验收按这个来，别自己发挥）</b>：</p>
 * <ol>
 *   <li><b>私人照片仍然只有自己可见</b>：家庭不是好友，家人的私人区一张都看不到
 *       （{@code /api/timeline}、{@code /api/place/*}、{@code /api/memory/*} 一行没改）；</li>
 *   <li><b>可见性铁律</b>：一张照片能被看到，当且仅当 ① 我是照片所有者，或
 *       ② 我是某家庭成员 <b>且</b> 该照片被放进了这个家庭的某个共享相册
 *       （{@code pr_album_photo} 有关联）。没有第三种。移除关联 / 退出家庭后立即不可见；</li>
 *   <li><b>一个用户同时只属于 1 个家庭</b>：创建 / 加入前都先查 {@code pr_family_member} 有没有自己的行；</li>
 *   <li><b>创建 / 加入要已注册账号</b>（{@code username != null}），否则 4001「请先注册账号」
 *       —— 家庭是跨设备的长期关系，跟绑手机号同口径；</li>
 *   <li><b>自定义文案一律 4001</b>（{@code BizException.param}），不新增错误码；
 *       越权不泄露存在性：非成员访问相册一律「相册不存在或无权访问」；</li>
 *   <li><b>多步删除必须在事务里</b>：解散家庭（关联→相册→成员→家庭）、删相册（关联→相册）、
 *       加入家庭（插家庭+插 OWNER 成员）—— 见各方法上的 {@code @Transactional}。</li>
 * </ol>
 *
 * <p>本类<b>只做业务判断与文案</b>，SQL 全在 {@link FamilyDao}；游标解析 / 编码、照片行→视图
 * 的转换直接复用 {@link PhotoService} 的同一份实现（同一个包，package-private 复用），
 * 保证相册时间线与 {@code /api/timeline} 的分页与字段口径完全不漂移。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FamilyService {

    private final FamilyDao familyDao;
    private final UserDao userDao;
    private final PhotoDao photoDao;
    private final PhotoService photoService;

    /* ---------------- 常量（SPEC §0.1） ---------------- */

    /** 家庭成员上限（<b>含 OWNER</b>；满了 → 4001「家庭人数已达上限」）。 */
    private static final int MAX_MEMBERS = 20;

    /**
     * 邀请码字符集：去掉了易混的 {@code I / O / 0 / 1}（SPEC §0.1-7）。
     * 8 位：{@code 32^8 ≈ 1.1e12} 种，撞车概率可忽略，唯一索引仍然兜底。
     */
    private static final String INVITE_CHARSET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    /** 邀请码长度（{@code pr_family.invite_code CHAR(8)}）。 */
    private static final int INVITE_LENGTH = 8;

    /** 邀请码最多重试次数（查重 + 唯一索引兜底撞车时的重试上限）。 */
    private static final int INVITE_MAX_ATTEMPTS = 50;

    /** 相册名 trim 后最长 20 字（{@code pr_album.name VARCHAR(30)} 留了余量）。 */
    private static final int ALBUM_NAME_MAX = 20;

    /** 单次「添加照片」最多 200 张（去重后）。 */
    private static final int ADD_PHOTOS_MAX = 200;

    private static final String ROLE_OWNER = "OWNER";
    private static final String ROLE_VIEWER = "VIEWER";

    /** 展示名兜底：{@code 用户{id}}（与 FamilyDao 里 SQL 的 {@code CONCAT('用户', u.id)} 同口径）。 */
    private static final String NAME_FALLBACK_PREFIX = "用户";

    /** 家庭名后缀：{@code {OWNER 展示名}的家}（创建时快照，不可改）。 */
    private static final String FAMILY_NAME_SUFFIX = "的家";

    /** 线程安全的随机源；{@link SecureRandom} 本身线程安全，做常量即可。 */
    private static final SecureRandom RANDOM = new SecureRandom();

    /* ---------------- 文案（契约写死，一字不改） ---------------- */

    private static final String MSG_NEED_REGISTER = "请先注册账号";
    private static final String MSG_ALREADY_IN_FAMILY = "你已经在一个家庭里了";
    private static final String MSG_IN_ANOTHER_FAMILY = "你已经在另一个家庭里了";
    private static final String MSG_INVALID_INVITE = "邀请码无效";
    private static final String MSG_FAMILY_FULL = "家庭人数已达上限";
    private static final String MSG_NOT_IN_FAMILY = "你还没有加入家庭";
    private static final String MSG_OWNER_ONLY = "只有家庭创建者可以这么做";
    private static final String MSG_CANNOT_REMOVE_SELF = "不能移除自己";
    private static final String MSG_TARGET_NOT_MEMBER = "该成员不在你的家庭里";
    private static final String MSG_ALBUM_NOT_FOUND = "相册不存在或无权访问";
    private static final String MSG_ALBUM_NAME_EMPTY = "相册名不能为空";
    private static final String MSG_ALBUM_NAME_TOO_LONG = "相册名最多 20 个字";
    private static final String MSG_ALBUM_NAME_TAKEN = "同一家庭里已经有一个同名相册";
    private static final String MSG_ALBUM_DELETE_FORBIDDEN = "只有相册创建者或家庭创建者可以删除相册";
    private static final String MSG_PLEASE_PICK_PHOTOS = "请选择照片";
    private static final String MSG_TOO_MANY_PHOTOS = "一次最多 200 张";
    private static final String MSG_ONLY_OWN_PHOTOS = "只能添加自己的照片";
    private static final String MSG_PHOTO_NOT_IN_ALBUM = "相册里没有这张照片";
    private static final String MSG_REMOVE_PHOTO_FORBIDDEN = "无权移除这张照片";

    /* ======================= 家庭 ======================= */

    /**
     * 当前用户的家庭信息（{@code GET /api/family/me}）。
     *
     * <p>未加入 → {@code {"inFamily": false}}（其余字段 null 被 non_null 省略）；
     * 已加入 → 家庭名 / 角色 / 邀请码 / 成员列表（OWNER 在前，其余按加入时间升序）。</p>
     */
    public FamilyDtos.FamilyInfo me(long userId) {
        OptionalLong familyId = familyDao.findFamilyIdByMember(userId);
        if (familyId.isEmpty()) {
            return FamilyDtos.FamilyInfo.notInFamily();
        }
        return familyInfo(familyId.getAsLong(), userId);
    }

    /**
     * 创建家庭：我成为 {@code OWNER}，生成 8 位邀请码，家庭名 = {@code {我的展示名}的家}。
     *
     * <p>三步（写家庭 + 写 OWNER 成员行 + 回读成员列表）在<b>同一个事务</b>里 ——
     * 只写了 {@code pr_family} 没写成员行的话，这个用户会「既已在家庭里、又查不到自己是成员」，
     * 之后 create 报「已经在一个家庭里了」、me 又说没加入，直接卡死。</p>
     *
     * <p>并发 / 撞码：{@code uk_pr_family_owner} 与 {@code uk_pr_family_invite} 两个唯一索引兜底 ——
     * 前者（同一用户重复创建）转「你已经在一个家庭里了」，后者（邀请码撞车）换一个码重试。</p>
     *
     * <p><b>并发串行化</b>：事务开头先 {@link FamilyDao#lockUser} 锁住当前用户行，
     * 再判「我是否已在某个家庭里」（否则并发的 create / join 会在预查与插成员行之间各自穿透，
     * 让同一个用户同时属于 2 个家庭）。</p>
     */
    @Transactional
    public FamilyDtos.FamilyInfo create(long userId) {
        UserDao.UserRow user = requireRegistered(userId);
        // 先锁自己这一行：同一个用户的 create / join 串行化（CR M-2，锁顺序：先 user 后 family）
        familyDao.lockUser(userId);
        if (familyDao.findFamilyIdByMember(userId).isPresent()) {
            throw BizException.param(MSG_ALREADY_IN_FAMILY);
        }
        String familyName = displayName(user.nickname(), user.username(), userId) + FAMILY_NAME_SUFFIX;
        for (int attempt = 1; attempt <= INVITE_MAX_ATTEMPTS; attempt++) {
            String inviteCode = generateInviteCode(null);
            try {
                long familyId = familyDao.insertFamily(userId, familyName, inviteCode);
                familyDao.insertMember(familyId, userId, ROLE_OWNER);
                log.info("[家庭] 创建 userId={} familyId={} name={}", userId, familyId, familyName);
                return familyInfo(familyId, userId);
            } catch (DuplicateKeyException e) {
                // 唯一索引只可能撞 owner_id 或 invite_code 两个之一：
                // 该用户已经有家庭（并发 create / 历史数据）→ 给明确文案
                if (familyDao.findFamilyByOwner(userId).isPresent()) {
                    throw BizException.param(MSG_ALREADY_IN_FAMILY);
                }
                // 否则是邀请码撞车 → 换一个码重试
                log.warn("[家庭] 邀请码撞车，重试 userId={} attempt={}", userId, attempt);
            }
        }
        throw new IllegalStateException("邀请码生成失败：连续 " + INVITE_MAX_ATTEMPTS + " 次撞车");
    }

    /**
     * 用邀请码加入家庭（{@code VIEWER}）。
     *
     * <p>幂等：已经在这个家庭里 → 直接返回 {@code FamilyInfo}（code=0）；
     * 已经在<b>另一个</b>家庭 → 4001「你已经在另一个家庭里了」（不泄露目标家庭信息）。</p>
     *
     * <p>成员数（含 OWNER）已经 20 → 4001「家庭人数已达上限」。</p>
     *
     * <p><b>并发串行化</b>（CR M-2）：拿到目标家庭后先 {@link FamilyDao#lockUser}（自己）再
     * {@link FamilyDao#lockFamily}（目标家庭），然后才做「当前归属判定 + 成员数判定」——
     * 前者防同一个用户被并发加进两个家庭，后者防 20 人上限被并发突破。
     * 加锁顺序固定「先自己、再家庭」，不会与另一个 join 交叉死锁。</p>
     */
    @Transactional
    public FamilyDtos.FamilyInfo join(long userId, String code) {
        requireRegistered(userId);
        // 邀请码归一：去首尾空白 + 转大写（前端可能传小写）
        String normalized = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            throw BizException.param(MSG_INVALID_INVITE);
        }
        FamilyDao.FamilyRow family = familyDao.findFamilyByInviteCode(normalized)
                .orElseThrow(() -> BizException.param(MSG_INVALID_INVITE));

        // 锁顺序：先锁自己（user）再锁目标家庭（family），避免死锁
        familyDao.lockUser(userId);
        familyDao.lockFamily(family.id());

        OptionalLong current = familyDao.findFamilyIdByMember(userId);
        if (current.isPresent()) {
            if (current.getAsLong() == family.id()) {
                return familyInfo(family.id(), userId);        // 已在该家庭 → 幂等成功
            }
            throw BizException.param(MSG_IN_ANOTHER_FAMILY);
        }
        if (familyDao.countMembers(family.id()) >= MAX_MEMBERS) {
            throw BizException.param(MSG_FAMILY_FULL);
        }
        try {
            familyDao.insertMember(family.id(), userId, ROLE_VIEWER);
        } catch (DuplicateKeyException e) {
            // 并发下同一用户同时点两次加入 → 重新看一次归属：在这次的家庭里就是幂等成功
            OptionalLong again = familyDao.findFamilyIdByMember(userId);
            if (again.isPresent() && again.getAsLong() == family.id()) {
                return familyInfo(family.id(), userId);
            }
            throw BizException.param(MSG_IN_ANOTHER_FAMILY);
        }
        log.info("[家庭] 加入 userId={} familyId={}", userId, family.id());
        return familyInfo(family.id(), userId);
    }

    /**
     * 退出家庭（{@code VIEWER}）/ 解散家庭（{@code OWNER}）。
     *
     * <ul>
     *   <li>{@code VIEWER}：删自己的成员行 <b>并清掉我的照片在这个家庭所有相册里的关联</b>
     *       —— 相册本身与其他人的照片保留；重新加入后需要重新往相册加照片（不做自动恢复）；</li>
     *   <li>{@code OWNER}：<b>解散</b> —— 该家庭的 {@code pr_album_photo / pr_album /
     *       pr_family_member / pr_family} 全删。<b>照片行（pr_photo）一行不动</b>，回归私人。</li>
     * </ul>
     *
     * <p>解散是四条 DELETE、退出是两条 DELETE，都必须同成败 —— 所以本方法 {@code @Transactional}。</p>
     *
     * @return 恒为 {@code {"inFamily": false}}（退出 / 解散之后就没有家庭了）
     */
    @Transactional
    public FamilyDtos.FamilyInfo leave(long userId) {
        long familyId = requireMembership(userId);
        Optional<FamilyDao.FamilyRow> found = familyDao.findFamilyById(familyId);
        if (found.isEmpty()) {
            // 成员行还在但家庭没了（正常流程走不到，级联删除是同事务的）：清掉孤儿行，按未加入返回
            familyDao.deleteMember(familyId, userId);
            log.warn("[家庭] 成员行没有对应家庭，已清理 userId={} familyId={}", userId, familyId);
            return FamilyDtos.FamilyInfo.notInFamily();
        }
        FamilyDao.FamilyRow family = found.get();
        if (family.ownerId() == userId) {
            familyDao.deleteFamilyCascade(familyId);
            log.info("[家庭] 解散（删人/删相册/删关联，照片行不动）userId={} familyId={}", userId, familyId);
            return FamilyDtos.FamilyInfo.notInFamily();
        }
        int unlinked = familyDao.deleteMemberAlbumPhotos(familyId, userId);
        familyDao.deleteMember(familyId, userId);
        log.info("[家庭] 退出（清掉我的照片的相册关联）userId={} familyId={} unlinkedPhotos={}",
                userId, familyId, unlinked);
        return FamilyDtos.FamilyInfo.notInFamily();
    }

    /**
     * 轮换邀请码（仅 OWNER）：新码与旧码不同、查重后更新 —— <b>旧码立即失效</b>。
     */
    @Transactional
    public FamilyDtos.InviteResp rotateInvite(long userId) {
        long familyId = requireMembership(userId);
        FamilyDao.FamilyRow family = familyDao.findFamilyById(familyId)
                .orElseThrow(() -> BizException.param(MSG_NOT_IN_FAMILY));
        requireOwner(family, userId);
        for (int attempt = 1; attempt <= INVITE_MAX_ATTEMPTS; attempt++) {
            // 排除旧码：轮换必须真的换一个码（否则前端看起来「点了没反应」）
            String code = generateInviteCode(family.inviteCode());
            try {
                familyDao.updateInviteCode(familyId, code);
                log.info("[家庭] 轮换邀请码 userId={} familyId={}", userId, familyId);
                return new FamilyDtos.InviteResp(code);
            } catch (DuplicateKeyException e) {
                log.warn("[家庭] 新邀请码撞车，重试 familyId={} attempt={}", familyId, attempt);
            }
        }
        throw new IllegalStateException("邀请码生成失败：连续 " + INVITE_MAX_ATTEMPTS + " 次撞车");
    }

    /**
     * OWNER 移除某个成员（{@code targetUserId}）。
     *
     * <p>不能移除自己（「不能移除自己」）、目标不在本家庭 →「该成员不在你的家庭里」。
     * 被移除的成员下一次请求就查不到 {@code pr_family_member} 行 → 立刻看不到家庭相册。</p>
     *
     * <p>两步（删成员行 + 清关联）必须同成败 —— 所以本方法 {@code @Transactional}；
     * 被移除成员的照片关联被清掉后，相册张数 / 封面 / 时间线天然一致（SPEC §0.1-15）。</p>
     *
     * <p><b>先校验后写</b>（CR M-3）：先 {@code deleteMember} 拿受影响行数，
     * 0 行说明目标本来就不是这个家庭的成员 → 立刻抛 4001，<b>不再对别人的关联发那条 DELETE</b>；
     * 只有删成功之后才清他的相册关联。</p>
     */
    @Transactional
    public void removeMember(long userId, Long targetUserId) {
        long familyId = requireMembership(userId);
        FamilyDao.FamilyRow family = familyDao.findFamilyById(familyId)
                .orElseThrow(() -> BizException.param(MSG_NOT_IN_FAMILY));
        requireOwner(family, userId);
        if (targetUserId == null) {
            // 缺参数按「不是一个有效成员」处理（不新增文案）
            throw BizException.param(MSG_TARGET_NOT_MEMBER);
        }
        if (targetUserId == userId) {
            throw BizException.param(MSG_CANNOT_REMOVE_SELF);
        }
        int affected = familyDao.deleteMember(familyId, targetUserId);
        if (affected == 0) {
            throw BizException.param(MSG_TARGET_NOT_MEMBER);
        }
        int unlinked = familyDao.deleteMemberAlbumPhotos(familyId, targetUserId);
        log.info("[家庭] 移除成员（清掉其照片的相册关联）userId={} target={} familyId={} unlinkedPhotos={}",
                userId, targetUserId, familyId, unlinked);
    }

    /* ======================= 共享相册 ======================= */

    /**
     * 家庭里的共享相册列表（{@code id DESC}，新建在前）。
     *
     * <p>每个相册要 count 与封面各查一次（N+1）：家庭相册量级很小，换来的是
     * 封面/张数的口径与 {@link #albumTimeline} 完全同一套 SQL，不会两处漂移。</p>
     */
    public FamilyDtos.AlbumListResp listAlbums(long userId) {
        long familyId = requireMembership(userId);
        List<FamilyDao.AlbumListRow> rows = familyDao.listAlbums(familyId);
        Map<Long, String> creatorNames = new HashMap<>();
        List<FamilyDtos.AlbumSummary> albums = new ArrayList<>(rows.size());
        for (FamilyDao.AlbumListRow row : rows) {
            albums.add(toAlbumSummary(row, creatorNames));
        }
        return new FamilyDtos.AlbumListResp(albums);
    }

    /**
     * 新建共享相册：任何家庭成员都可以建。
     *
     * <p>name trim 后 1–20 字；同家庭重名由 {@code uk_pr_album_family_name} 兜底
     * （捕获 {@link DuplicateKeyException} 转「同一家庭里已经有一个同名相册」）。
     * 创建后不支持改名、不支持转移。</p>
     */
    public FamilyDtos.AlbumSummary createAlbum(long userId, String name) {
        long familyId = requireMembership(userId);
        String albumName = name == null ? "" : name.trim();
        if (albumName.isEmpty()) {
            throw BizException.param(MSG_ALBUM_NAME_EMPTY);
        }
        if (albumName.length() > ALBUM_NAME_MAX) {
            throw BizException.param(MSG_ALBUM_NAME_TOO_LONG);
        }
        long albumId;
        try {
            albumId = familyDao.insertAlbum(familyId, albumName, userId);
        } catch (DuplicateKeyException e) {
            throw BizException.param(MSG_ALBUM_NAME_TAKEN);
        }
        log.info("[相册] 新建 userId={} familyId={} albumId={} name={}", userId, familyId, albumId, albumName);
        // 新建的相册必然是空的：photoCount=0，没有封面 → cover 四个字段 null（non_null 下省略）
        return new FamilyDtos.AlbumSummary(albumId, albumName, userId, displayNameById(userId),
                0, null, null, null, null);
    }

    /**
     * 删除共享相册：只有<b>相册创建者</b>或<b>家庭 OWNER</b>可以删。
     *
     * <p>删 {@code pr_album_photo} + {@code pr_album}（两步同事务），<b>照片本身不动</b>。</p>
     */
    @Transactional
    public void deleteAlbum(long userId, long albumId) {
        FamilyDao.AlbumRow album = requireAlbumInMyFamily(userId, albumId);
        if (album.createdBy() != userId && !familyDao.isFamilyOwner(album.familyId(), userId)) {
            throw BizException.param(MSG_ALBUM_DELETE_FORBIDDEN);
        }
        familyDao.deleteAlbum(albumId);
        log.info("[相册] 删除 userId={} albumId={}", userId, albumId);
    }

    /**
     * 往相册里挑照片（任何家庭成员都可以，但<b>只能加自己的</b>照片）。
     *
     * <ol>
     *   <li>{@code photoIds} 空 → 4001「请选择照片」；去重后 &gt;200 → 4001「一次最多 200 张」；</li>
     *   <li><b>先全量校验再写</b>：每张必须 {@code user_id == 我 AND deleted = 0 AND dup_of IS NULL}
     *       （{@link PhotoDao#byIds} 就是这条谓词），<b>有一张不合法整批 4001「只能添加自己的照片」</b>，
     *       不允许部分成功；</li>
     *   <li><b>一次取已有集合、只在差集上 INSERT</b>（CR M-4）：{@link FamilyDao#photoIdsInAlbum} 一把
     *       拿到「已在相册里」的 id 集合，已经在的不发任何 SQL，并发撞唯一键（{@code DuplicateKeyException}）
     *       由 {@link FamilyDao#insertAlbumPhoto} 兜底成 skipped；
     *       → 返回 {@code {added, skipped}}，{@code added} = 实际新插成功数、
     *       {@code skipped} = 去重后总数 − {@code added}（幂等语义不变）。</li>
     * </ol>
     *
     * <p>第 2 步用「返回行数 == 去重后 id 数」判全量合法：{@code byIds} 会丢掉别人的 / 不存在 /
     * 已删 / 重复残留的行，少一行就说明这批里有不合法的。</p>
     */
    @Transactional
    public FamilyDtos.AddPhotosResp addPhotos(long userId, long albumId, List<Long> photoIds) {
        requireAlbumInMyFamily(userId, albumId);
        List<Long> ids = normalizePhotoIds(photoIds);
        List<PhotoDao.PhotoRow> mine = photoDao.byIds(userId, ids);
        if (mine.size() != ids.size()) {
            // 整批不落：事务里先抛，前面也不会写任何 pr_album_photo 行
            throw BizException.param(MSG_ONLY_OWN_PHOTOS);
        }
        // 一次取回「已在相册里」的集合（200 张不再变成 400 条 SQL）
        Set<Long> alreadyInAlbum = familyDao.photoIdsInAlbum(albumId);
        int added = 0;
        for (Long photoId : ids) {
            if (alreadyInAlbum.contains(photoId)) {
                continue;                               // 已在相册里 → 跳过，一条 SQL 都不发
            }
            if (familyDao.insertAlbumPhoto(albumId, photoId, userId)) {
                added++;
            }
            // 否则是并发下被别人抢先插进去了（唯一键兜底）→ 计入 skipped
        }
        int skipped = ids.size() - added;
        log.info("[相册] 加照片 userId={} albumId={} added={} skipped={}", userId, albumId, added, skipped);
        return new FamilyDtos.AddPhotosResp(added, skipped);
    }

    /**
     * 从相册里移除一张照片（<b>只删关联，不删原图</b>）。
     *
     * <p>权限 = 照片所有者本人 / 相册创建者 / 家庭 OWNER；其它成员 → 4001「无权移除这张照片」；
     * 照片本来就不在相册里 → 4001「相册里没有这张照片」（先判这个，避免对不存在的关联报权限）。</p>
     */
    public void removePhoto(long userId, long albumId, long photoId) {
        FamilyDao.AlbumRow album = requireAlbumInMyFamily(userId, albumId);
        if (!familyDao.existsAlbumPhoto(albumId, photoId)) {
            throw BizException.param(MSG_PHOTO_NOT_IN_ALBUM);
        }
        OptionalLong photoOwner = familyDao.findPhotoOwnerId(photoId);
        boolean isPhotoOwner = photoOwner.isPresent() && photoOwner.getAsLong() == userId;
        boolean isAlbumCreator = album.createdBy() == userId;
        boolean isFamilyOwner = familyDao.isFamilyOwner(album.familyId(), userId);
        if (!isPhotoOwner && !isAlbumCreator && !isFamilyOwner) {
            throw BizException.param(MSG_REMOVE_PHOTO_FORBIDDEN);
        }
        if (familyDao.deleteAlbumPhoto(albumId, photoId) == 0) {
            // 并发下已经被别人移掉了：仍然是「相册里没有这张照片」
            throw BizException.param(MSG_PHOTO_NOT_IN_ALBUM);
        }
        log.info("[相册] 移除照片 userId={} albumId={} photoId={}", userId, albumId, photoId);
    }

    /**
     * 相册时间线：{@code shot_day DESC, id DESC} 游标分页，每项带作者（{@code ownerId / ownerName}）。
     *
     * <p>分页口径<b>完全复用</b> {@code /api/timeline}：
     * {@code size} clamp 到 1..60、游标 {@code base64("yyyy-MM-dd|id")}、
     * 取 {@code size + 1} 判 hasMore、非法游标 4001「分页游标非法」
     * （{@link PhotoService#parseCursor} / {@link PhotoService#encodeCursor} 是同一份实现）。</p>
     *
     * <p>返回体复用 {@link PhotoDtos.TimelinePage}（字段名与 {@code /api/timeline} 一致）。</p>
     */
    public PhotoDtos.TimelinePage albumTimeline(long userId, long albumId, String cursor, int size) {
        requireAlbumInMyFamily(userId, albumId);
        int pageSize = Math.max(1, Math.min(size, 60));
        PhotoService.CursorAnchor anchor = photoService.parseCursor(cursor);
        LocalDate cursorDay = anchor == null ? null : anchor.day();
        Long cursorId = anchor == null ? null : anchor.id();
        List<FamilyDao.AlbumPhotoRow> rows =
                familyDao.albumPhotosPage(albumId, cursorDay, cursorId, pageSize + 1);
        boolean hasMore = rows.size() > pageSize;
        if (hasMore) {
            rows = rows.subList(0, pageSize);
        }
        FamilyDao.AlbumPhotoRow last = rows.isEmpty() ? null : rows.get(rows.size() - 1);
        String next = hasMore && last != null
                ? photoService.encodeCursor(last.photo().shotDay(), last.photo().id())
                : null;
        List<PhotoDtos.PhotoView> items = rows.stream()
                .map(r -> photoService.toAlbumView(r.photo(), r.ownerId(), r.ownerName()))
                .toList();
        return new PhotoDtos.TimelinePage(items, next, hasMore);
    }

    /* ======================= 工具（SPEC §二.3） ======================= */

    /**
     * 要求「已注册账号」：{@code pr_user.username != null}，否则 4001「请先注册账号」。
     *
     * <p>匿名用户的私人照片一切照旧，只是不能建 / 加入家庭 —— 家庭是跨设备的长期关系。</p>
     */
    private UserDao.UserRow requireRegistered(long userId) {
        UserDao.UserRow row = userDao.findById(userId).orElse(null);
        if (row == null || row.username() == null) {
            throw BizException.param(MSG_NEED_REGISTER);
        }
        return row;
    }

    /** 要求已加入某个家庭，返回家庭 id；未加入 → 4001「你还没有加入家庭」。 */
    private long requireMembership(long userId) {
        return familyDao.findFamilyIdByMember(userId)
                .orElseThrow(() -> BizException.param(MSG_NOT_IN_FAMILY));
    }

    /**
     * 要求「相册存在且属于我的家庭」，返回相册行。
     *
     * <p><b>越权不泄露存在性</b>：我没加入家庭 / 相册不存在 / 相册属于别的家庭 —— 三种情况
     * 统一 4001「相册不存在或无权访问」。</p>
     */
    private FamilyDao.AlbumRow requireAlbumInMyFamily(long userId, long albumId) {
        OptionalLong familyId = familyDao.findFamilyIdByMember(userId);
        if (familyId.isEmpty()) {
            throw BizException.param(MSG_ALBUM_NOT_FOUND);
        }
        Optional<FamilyDao.AlbumRow> album = familyDao.findAlbum(albumId);
        if (album.isEmpty() || album.get().familyId() != familyId.getAsLong()) {
            throw BizException.param(MSG_ALBUM_NOT_FOUND);
        }
        return album.get();
    }

    /** 非 OWNER → 4001「只有家庭创建者可以这么做」（OWNER 以 {@code pr_family.owner_id} 为准）。 */
    private static void requireOwner(FamilyDao.FamilyRow family, long userId) {
        if (family.ownerId() != userId) {
            throw BizException.param(MSG_OWNER_ONLY);
        }
    }

    /**
     * 展示名：{@code nickname}（空白取 {@code username}，再空取 {@code 用户{id}}）。
     *
     * <p>与 {@link FamilyDao#albumPhotosPage} 里那段 {@code CASE WHEN} 同一口径：
     * 成员列表 / 家庭名 / 相册创建者名 / 时间线作者名都是这一条规则。</p>
     */
    static String displayName(String nickname, String username, long userId) {
        String nick = nickname == null ? "" : nickname.trim();
        if (!nick.isEmpty()) {
            return nick;
        }
        String account = username == null ? "" : username.trim();
        if (!account.isEmpty()) {
            return account;
        }
        return NAME_FALLBACK_PREFIX + userId;
    }

    /** 按 user id 取展示名（用户行不存在时也用 {@code 用户{id}} 兜底，不返回 null）。 */
    private String displayNameById(long userId) {
        String name = familyDao.findDisplayName(userId);
        return name == null || name.isEmpty() ? NAME_FALLBACK_PREFIX + userId : name;
    }

    /**
     * 生成 8 位邀请码：字符集见 {@link #INVITE_CHARSET}，先查重（{@code findFamilyByInviteCode}）。
     *
     * @param exclude 不允许等于的旧码（轮换时传旧码，保证真的换了一个）；首次创建传 null
     */
    private String generateInviteCode(String exclude) {
        for (int attempt = 1; attempt <= INVITE_MAX_ATTEMPTS; attempt++) {
            String code = randomInviteCode();
            if (exclude != null && exclude.equals(code)) {
                continue;
            }
            if (familyDao.findFamilyByInviteCode(code).isEmpty()) {
                return code;
            }
            log.warn("[家庭] 随机到的邀请码已存在，重试 attempt={}", attempt);
        }
        // 32^8 ≈ 1.1e12 种可能，连撞 50 次不现实：到这儿说明随机源或数据有问题，交全局兜底 5000
        throw new IllegalStateException("邀请码生成失败：连续 " + INVITE_MAX_ATTEMPTS + " 次撞车");
    }

    /** 纯随机：{@link SecureRandom} 取 {@value #INVITE_LENGTH} 位，字符集内均匀分布。 */
    private static String randomInviteCode() {
        StringBuilder sb = new StringBuilder(INVITE_LENGTH);
        for (int i = 0; i < INVITE_LENGTH; i++) {
            sb.append(INVITE_CHARSET.charAt(RANDOM.nextInt(INVITE_CHARSET.length())));
        }
        return sb.toString();
    }

    /**
     * 归一 {@code photoIds}：去 null、去重（保序），并做「空 / 超过 200」两条校验。
     *
     * @throws BizException 4001「请选择照片」/「一次最多 200 张」
     */
    private static List<Long> normalizePhotoIds(List<Long> photoIds) {
        if (photoIds == null || photoIds.isEmpty()) {
            throw BizException.param(MSG_PLEASE_PICK_PHOTOS);
        }
        LinkedHashSet<Long> unique = new LinkedHashSet<>();
        for (Long id : photoIds) {
            if (id != null) {
                unique.add(id);
            }
        }
        if (unique.isEmpty()) {
            throw BizException.param(MSG_PLEASE_PICK_PHOTOS);
        }
        if (unique.size() > ADD_PHOTOS_MAX) {
            throw BizException.param(MSG_TOO_MANY_PHOTOS);
        }
        return new ArrayList<>(unique);
    }

    /**
     * 相册行 → {@code AlbumSummary}：张数 + 封面（{@code shot_day DESC, id DESC} 第一张）。
     *
     * <p>封面滤镜三字段的口径与 {@code PlaceSummary} 完全一致（复用
     * {@link PhotoService#filterStrengthForView}：原片省略、存量 NULL → 100）；
     * 空相册没有封面 → 四个 cover 字段全是 null（non_null 下 JSON 里省略）。</p>
     *
     * @param creatorNames 创建者名缓存（同一次列表请求里避免同一个人重复查库）
     */
    private FamilyDtos.AlbumSummary toAlbumSummary(FamilyDao.AlbumListRow row, Map<Long, String> creatorNames) {
        int photoCount = familyDao.albumPhotoCount(row.id());
        PhotoDao.PhotoRow cover = familyDao.albumCover(row.id());
        String creatorName = creatorNames.computeIfAbsent(row.createdBy(), this::displayNameById);
        return new FamilyDtos.AlbumSummary(
                row.id(),
                row.name(),
                row.createdBy(),
                creatorName,
                photoCount,
                cover == null ? null : cover.id(),
                cover == null ? null : cover.filterId(),
                cover == null ? null : cover.filterVersion(),
                cover == null ? null
                        : PhotoService.filterStrengthForView(cover.filterId(), cover.filterStrength()));
    }

    /** 供 {@code FamilyService} 自己回读家庭信息（成员列表 + 我的角色）。 */
    private FamilyDtos.FamilyInfo familyInfo(long familyId, long meId) {
        Optional<FamilyDao.FamilyRow> found = familyDao.findFamilyById(familyId);
        if (found.isEmpty()) {
            // 成员行在、家庭没了（正常流程走不到）：按未加入返回，避免 5000
            return FamilyDtos.FamilyInfo.notInFamily();
        }
        FamilyDao.FamilyRow family = found.get();
        List<FamilyDtos.FamilyMember> members = familyDao.listMembers(familyId).stream()
                .map(m -> new FamilyDtos.FamilyMember(
                        m.userId(),
                        displayName(m.nickname(), m.username(), m.userId()),
                        m.role(),
                        m.userId() == meId))
                .toList();
        String myRole = members.stream()
                .filter(FamilyDtos.FamilyMember::isMe)
                .map(FamilyDtos.FamilyMember::role)
                .findFirst()
                .orElse(ROLE_VIEWER);
        return new FamilyDtos.FamilyInfo(true, family.id(), family.name(), myRole,
                family.inviteCode(), members.size(), members);
    }
}
