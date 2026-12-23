package com.ysj.photorecall.service;

import com.ysj.photorecall.common.BizException;
import com.ysj.photorecall.config.ObjectStorageService;
import com.ysj.photorecall.dao.PhotoDao;
import com.ysj.photorecall.dao.ShareDao;
import com.ysj.photorecall.dto.ShareDtos;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 分享卡片 + 只读链接（公开分享）的业务逻辑（SPEC 2026-12-23 §二.3）。
 *
 * <p>口径要点（都在这里落，Controller 只搬参数）：</p>
 * <ol>
 *   <li><b>谁能分享</b>：照片所有者本人（匿名用户也行）；{@code photoId} 必须是自己
 *       {@code deleted = 0 AND dup_of IS NULL} 的照片，否则 4001「照片不存在」；</li>
 *   <li><b>有效分享</b> = {@code revoked = 0 AND expire_at > NOW()}，
 *       <b>读取时判定</b>（没有定时任务）；失效（不存在 / 已撤销 / 已过期）
 *       → 公开 meta 4001「这个分享已失效」，公开 thumb 由 Controller 回 HTTP 404；</li>
 *   <li><b>一张照片同时只保留 1 条有效分享</b>：命中有效分享 → 复用同一条（只更新 caption，
 *       {@code expire_at} 不变，返回同一个 key）；否则新建（{@code expire_at = now + 7 天}）——
 *       所以「撤销 / 过期后重新分享」必然是新 key；</li>
 *   <li><b>caption</b>：{@code trim} 后空串（或没传）→ null；按 Unicode 码点计 ≤ 20，超了 4001
 *       「文案最多 20 个字」（<b>不是</b> UTF-16 长度：一个 emoji 算 1 个字）；</li>
 *   <li><b>浏览次数</b>：只有 {@link #publicView} 成功时 +1，{@link #publicThumb} 不计。</li>
 * </ol>
 *
 * <p><b>不新增错误码</b>：所有失败都是 {@code PARAM_INVALID}(4001) + 契约里写死的那几句话。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShareService {

    /** 线程安全的随机源（{@link SecureRandom} 本身线程安全，做常量即可，与 FamilyService 一致）。 */
    private static final SecureRandom RANDOM = new SecureRandom();

    /** base62：大写 + 小写 + 数字，62 个字符。 */
    private static final String KEY_CHARSET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    /** key 长度（SPEC §0.1-4：16 位 base62 → 62^16 ≈ 4.7e28，不可枚举）。 */
    private static final int KEY_LENGTH = 16;

    /** key 生成最多试多少次（SPEC §二.3：查重 + 唯一索引兜底，放宽到 30 次）。 */
    private static final int KEY_MAX_ATTEMPTS = 30;

    /** 有效期固定 7 天（SPEC §0.1-5，v1 不做有效期选项 / 续期）。 */
    private static final int EXPIRE_DAYS = 7;

    /** 文案按码点的字数上限（SPEC §0.1-7）。 */
    private static final int CAPTION_MAX_CODE_POINTS = 20;

    /** 「我的分享」一次最多给多少条（SPEC §一.2）。 */
    private static final int MINE_LIMIT = 100;

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** 契约写死的文案（一字不改；全部走 PARAM_INVALID 4001）。 */
    private static final String MSG_PHOTO_NOT_FOUND = "照片不存在";
    private static final String MSG_CAPTION_TOO_LONG = "文案最多 20 个字";
    private static final String MSG_SHARE_INVALID = "这个分享已失效";
    private static final String MSG_SHARE_NOT_FOUND = "分享不存在";

    private final ShareDao shareDao;
    private final PhotoDao photoDao;
    private final ObjectStorageService storage;

    /* ======================= 创建 / 复用分享 ======================= */

    /**
     * {@code POST /api/share}：给「我的一张照片」建（或复用）一条有效分享。
     *
     * @param photoId   照片 id；null（body 缺失 / 字段缺失 / 非数字在 web/dto 里已被转成 null）
     *                  → 4001「照片不存在」，不落到 5000
     * @param captionRaw 文案原文（可 null）；{@code trim} 后空串 → null
     *
     * <p>顺序与 SPEC §二.3 一致：<b>先校验照片，再归一 caption</b>（照片不合法时哪怕文案也超长，
     * 回的仍是「照片不存在」）。</p>
     *
     * <p>「复用」的判据是 {@link ShareDao#findActiveByOwnerAndPhoto}（{@code revoked = 0 AND
     * expire_at > now}，按 id DESC 取一条）：命中 → 只 {@code updateCaption}（{@code expire_at}
     * 不变、key 不变、{@code view_count} 不变）；没命中（首次 / 已撤销 / 已过期）→ 建新行
     * （新 key、{@code expire_at = now + 7 天}、{@code view_count = 0}、{@code revoked = 0}）。</p>
     *
     * <p>整个方法在一个事务里：复用分支只有一条 UPDATE；新建分支撞 {@code uk_pr_share_key}
     * 时换 key 重试（MySQL 不因唯一键冲突中止事务，重试仍在同一事务内）。</p>
     *
     * <p><b>并发</b>：照片校验与 caption 校验通过后先 {@link ShareDao#lockPhoto} 锁住该照片行，
     * 把同一张照片上的并发 create 串行化（第二个请求会等第一个事务提交后再查一次
     * {@code findActiveByOwnerAndPhoto}，命中就复用同一条），避免「查不到 → 各自插一条」漏成 2 条有效分享。
     * 照片不存在 / caption 超长直接 4001、不拿锁。</p>
     */
    @Transactional
    public ShareDtos.ShareCreateResp create(long userId, Long photoId, String captionRaw) {
        if (photoId == null) {
            throw BizException.param(MSG_PHOTO_NOT_FOUND);
        }
        // ① 只能分享自己的、活着且不是「重复残留」的照片。
        //    findById 按 user_id 过滤（不是我的 / 不存在 / 已删 → null），但它**没过滤 dup_of IS NULL**，
        //    所以再用 byIds（同口径 deleted = 0 AND dup_of IS NULL）补一刀：被判重复的残留行也算「照片不存在」。
        if (photoDao.findById(userId, photoId) == null
                || photoDao.byIds(userId, List.of(photoId)).isEmpty()) {
            throw BizException.param(MSG_PHOTO_NOT_FOUND);
        }
        // ② caption 归一（trim → 空→null；码点 > 20 → 4001）
        String caption = normalizeCaption(captionRaw);

        // ③ 串行化点：锁住这张照片的 pr_photo 行（SELECT ... FOR UPDATE）。
        //    放在 caption 校验之后（参数不合法就直接 4001、连锁都不拿），findActiveByOwnerAndPhoto 之前。
        //    下面「查有效分享 → 没有就插一条」是读+写两步，并发下两个请求会各自查不到、各自插一条
        //    （同一张照片 2 条有效分享，撤销一条另一条还活着）；锁在同一事务内，提交 / 回滚 / 抛异常时
        //    MySQL 自动释放，不需要显式解锁。
        shareDao.lockPhoto(photoId);

        LocalDateTime now = LocalDateTime.now();
        // ④ 已有有效分享 → 复用同一条（只改 caption，expire_at / key 不动）
        ShareDao.ShareRow active = shareDao.findActiveByOwnerAndPhoto(userId, photoId, now);
        if (active != null) {
            shareDao.updateCaption(active.id(), caption);
            log.info("[分享] 复用 userId={} photoId={} id={} key={} caption={}",
                    userId, photoId, active.id(), active.shareKey(), caption);
            return new ShareDtos.ShareCreateResp(
                    active.shareKey(), active.expireAt().format(TS), caption);
        }
        // ⑤ 没有有效分享 → 新建（新 key），到期时间 = 现在 + 7 天
        LocalDateTime expireAt = now.plusDays(EXPIRE_DAYS);
        for (int attempt = 1; attempt <= KEY_MAX_ATTEMPTS; attempt++) {
            String key = randomKey();
            if (shareDao.existsKey(key)) {
                log.warn("[分享] 随机到的 key 已存在，重试 attempt={}", attempt);
                continue;
            }
            try {
                long id = shareDao.insertShare(key, photoId, userId, caption, expireAt);
                log.info("[分享] 新建 userId={} photoId={} id={} key={} expireAt={} caption={}",
                        userId, photoId, id, key, expireAt.format(TS), caption);
                return new ShareDtos.ShareCreateResp(key, expireAt.format(TS), caption);
            } catch (DuplicateKeyException e) {
                // 并发下 existsKey 查重会穿透：唯一索引 uk_pr_share_key 兜底 → 换一个 key 重试
                log.warn("[分享] key 撞唯一索引，重试 userId={} photoId={} attempt={}", userId, photoId, attempt);
            }
        }
        // 62^16 种可能，连撞 30 次不现实：到这儿说明随机源或数据有问题，交全局兜底 5000
        throw new IllegalStateException("分享 key 生成失败：连续 " + KEY_MAX_ATTEMPTS + " 次撞车");
    }

    /* ======================= 我的分享 ======================= */

    /**
     * {@code GET /api/share/mine}：我建过的分享（{@code id DESC}，最多 100 条，
     * <b>不过滤 revoked / 过期</b>）。
     *
     * <p>照片的 {@code shot_day / city} 一次 {@link PhotoDao#byIds} 批量取（{@code IN (...)}，
     * 同样带 {@code user_id / deleted = 0 / dup_of IS NULL}）：这是「JOIN 照片」的等价写法，
     * 少 N 次往返。<b>查不到照片的分享行直接跳过、不造假数据</b>（正常不会发生 —— 删照片时
     * {@code PhotoService#delete} 已在同一事务里联删分享行，这里只是兜底：手工改库 / 历史遗留行）。</p>
     *
     * <p>冲印风格三列（{@code filterId / filterVersion / filterStrength}，2026-12-23c 补丁）
     * 跟 {@code shot_day / city} 来自<b>同一个</b> {@code PhotoRow}（{@link PhotoDao#byIds} 本来就取这
     * 三列），不另写一套取数口径；展示规则也复用 {@code PhotoService.filterStrengthForView}：
     * 原片（{@code filterId == null}）→ 三个都 null（{@code non_null} 下 JSON 省略），
     * 有滤镜但库里 {@code filter_strength} 为 NULL（存量行）→ 100。三列在写入时是一起写的，
     * 所以 {@code filterId == null} 时 {@code filterVersion} 在库里也是 NULL。</p>
     *
     * <p>{@code active = revoked == 0 && expire_at > now}：过期判定就在读取这一刻做，
     * 不做定时任务。</p>
     */
    public ShareDtos.ShareMineResp mine(long userId) {
        List<ShareDao.ShareRow> rows = shareDao.listByOwner(userId, MINE_LIMIT);
        if (rows.isEmpty()) {
            return new ShareDtos.ShareMineResp(List.of());
        }
        LocalDateTime now = LocalDateTime.now();

        List<Long> photoIds = rows.stream().map(ShareDao.ShareRow::photoId).toList();
        Map<Long, PhotoDao.PhotoRow> photos = new LinkedHashMap<>();
        for (PhotoDao.PhotoRow p : photoDao.byIds(userId, photoIds)) {
            photos.put(p.id(), p);
        }

        List<ShareDtos.ShareItem> items = new ArrayList<>(rows.size());
        for (ShareDao.ShareRow r : rows) {
            PhotoDao.PhotoRow photo = photos.get(r.photoId());
            if (photo == null) {
                // 照片行缺了（正常已联删）→ 跳过该行，不编造 day / city
                log.warn("[分享] mine 跳过：照片行已不存在 shareId={} key={} photoId={}",
                        r.id(), r.shareKey(), r.photoId());
                continue;
            }
            boolean active = !r.revoked() && r.expireAt() != null && r.expireAt().isAfter(now);
            items.add(new ShareDtos.ShareItem(
                    r.shareKey(),
                    r.photoId(),
                    photo.shotDay() == null ? null : photo.shotDay().format(DAY),
                    photo.city(),
                    r.caption(),
                    photo.filterId(),
                    photo.filterVersion(),
                    // 与 PhotoView / PlaceSummary / PublicShareResp 同一条展示口径：
                    // 原片 → null（non_null 下三字段省略）；有滤镜但库里 filter_strength 是 NULL（存量行）→ 100
                    PhotoService.filterStrengthForView(photo.filterId(), photo.filterStrength()),
                    "/api/photo/" + r.photoId() + "/thumb",
                    r.createTime() == null ? null : r.createTime().format(TS),
                    r.expireAt() == null ? null : r.expireAt().format(TS),
                    active,
                    r.viewCount()));
        }
        return new ShareDtos.ShareMineResp(items);
    }

    /* ======================= 撤销 ======================= */

    /**
     * {@code DELETE /api/share/{key}}：撤销我的一条分享（{@code revoked = 1}）。
     *
     * <p>不存在 / 不是我的 → 4001「分享不存在」（<b>同一句话，不泄露 key 是否存在</b>）；
     * 重复撤销幂等成功（已经是 {@code revoked = 1} 再置一次还是 1）。</p>
     */
    public void revoke(long userId, String shareKey) {
        if (shareKey == null || shareKey.isBlank()) {
            throw BizException.param(MSG_SHARE_NOT_FOUND);
        }
        ShareDao.ShareRow row = shareDao.findByKey(shareKey);
        if (row == null || row.ownerId() != userId) {
            throw BizException.param(MSG_SHARE_NOT_FOUND);
        }
        shareDao.revoke(row.id());
        log.info("[分享] 撤销 userId={} key={} id={} photoId={}", userId, shareKey, row.id(), row.photoId());
    }

    /* ======================= 公开只读页（无令牌） ======================= */

    /**
     * {@code GET /api/pub/share/{key}}：只读页的卡片数据 + 浏览计数 +1。
     *
     * <p>失效（不存在 / {@code revoked = 1} / {@code expire_at <= now}）→ 4001「这个分享已失效」。</p>
     *
     * <p>照片行按 {@link PhotoDao#findByIdAny}（{@code deleted = 0 AND dup_of IS NULL}）取，
     * 取不到同样回「这个分享已失效」（删除是真删，但万一留下孤行也不能当有效分享给数据）。</p>
     *
     * <p>只回卡片需要的字段（day / city / caption / 滤镜三件套 / 公开 thumbUrl），
     * <b>不露用户名、userId 或任何其它数据</b>。</p>
     *
     * <p><b>计数的两个前置都要先过</b>：分享有效（{@link #requireActive}）<b>且</b>照片行还在
     * （{@link PhotoDao#findByIdAny} 非 null），才 {@link ShareDao#incrementViewCount} ——
     * 照片行缺失时回的是「这个分享已失效」，那次访问不计入浏览数（SPEC §0.1-8「成功时 +1」）。</p>
     */
    public ShareDtos.PublicShareResp publicView(String key) {
        ShareDao.ShareRow share = requireActive(key);
        // 先取照片行：分享行还在但照片行已不可见（孤行 / 被判重复）时，这次访问算失败，
        // 不能计入浏览次数 —— 必须放在 incrementViewCount 之前。
        PhotoDao.PhotoRow photo = photoDao.findByIdAny(share.photoId());
        if (photo == null) {
            throw BizException.param(MSG_SHARE_INVALID);
        }
        // 浏览次数：一次「打开展示」一次 +1（thumb 请求不计），只有上面两道判定都过了才加
        shareDao.incrementViewCount(share.id());
        return new ShareDtos.PublicShareResp(
                photo.shotDay() == null ? null : photo.shotDay().format(DAY),
                photo.city(),
                share.caption(),
                photo.filterId(),
                photo.filterVersion(),
                // 与 PhotoView / PlaceSummary 同一条展示口径：原片 → null（non_null 下三字段省略）；
                // 有滤镜但库里 filter_strength 是 NULL（存量行）→ 100；0 是合法强度不能当缺省
                PhotoService.filterStrengthForView(photo.filterId(), photo.filterStrength()),
                "/api/pub/share/" + share.shareKey() + "/thumb");
    }

    /**
     * {@code GET /api/pub/share/{key}/thumb}：公开缩略图字节。
     *
     * <p>与 {@link #publicView} 同一套失效判定，但<b>不计数</b>；任何一环拿不到就返回 null，
     * 由 Controller 回 <b>HTTP 404</b>（与既有 {@code /api/photo/{id}/thumb} 一致 ——
     * 图片标签看不出信封，404 才是前端能用的信号）。</p>
     */
    public byte[] publicThumb(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        ShareDao.ShareRow share = shareDao.findByKey(key);
        if (!isValid(share)) {
            return null;
        }
        PhotoDao.PhotoRow photo = photoDao.findByIdAny(share.photoId());
        if (photo == null) {
            return null;
        }
        byte[] bytes = storage.get(photo.thumbKey());
        if (bytes == null) {
            log.warn("[分享] 缩略图字节缺失 key={} photoId={} thumbKey={}",
                    key, share.photoId(), photo.thumbKey());
        }
        return bytes;
    }

    /* ======================= 内部 ======================= */

    /** 取有效分享；不存在 / 已撤销 / 已过期（{@code expire_at <= now}）一律 4001「这个分享已失效」。 */
    private ShareDao.ShareRow requireActive(String key) {
        if (key == null || key.isBlank()) {
            throw BizException.param(MSG_SHARE_INVALID);
        }
        ShareDao.ShareRow share = shareDao.findByKey(key);
        if (!isValid(share)) {
            throw BizException.param(MSG_SHARE_INVALID);
        }
        return share;
    }

    /**
     * 有效分享判定（SPEC §0.1-5）：<b>只有 {@code revoked = 0 AND expire_at > now} 才有效</b>。
     * 过期不靠定时任务，就在读的时候比一次。
     */
    private static boolean isValid(ShareDao.ShareRow share) {
        return share != null
                && !share.revoked()
                && share.expireAt() != null
                && share.expireAt().isAfter(LocalDateTime.now());
    }

    /**
     * caption 归一（SPEC §0.1-7）：{@code trim} → 空串视为 null；
     * 按 <b>Unicode 码点</b>计 ≤ 20（{@code codePointCount}，一个 emoji 算 1 个字，
     * 不能用 {@code length()} —— 21 个 emoji 的 UTF-16 长度是 42）；超了 4001「文案最多 20 个字」。
     * 不限制字符种类。
     */
    private static String normalizeCaption(String captionRaw) {
        if (captionRaw == null) {
            return null;
        }
        String trimmed = captionRaw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int codePoints = trimmed.codePointCount(0, trimmed.length());
        if (codePoints > CAPTION_MAX_CODE_POINTS) {
            throw BizException.param(MSG_CAPTION_TOO_LONG);
        }
        return trimmed;
    }

    /** 纯随机：{@link SecureRandom} 取 {@value #KEY_LENGTH} 位 base62，字符集内均匀分布。 */
    private static String randomKey() {
        StringBuilder sb = new StringBuilder(KEY_LENGTH);
        for (int i = 0; i < KEY_LENGTH; i++) {
            sb.append(KEY_CHARSET.charAt(RANDOM.nextInt(KEY_CHARSET.length())));
        }
        return sb.toString();
    }
}
