package com.ysj.photorecall.service;

import com.ysj.photorecall.config.ObjectStorageService;
import com.ysj.photorecall.dao.FamilyDao;
import com.ysj.photorecall.dao.PhotoDao;
import com.ysj.photorecall.dao.ShareDao;
import com.ysj.photorecall.dto.ImportDtos;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.common.BizException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 照片写读的主服务：上传落库、时间线、那年今日、缩略图取字节。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PhotoService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyyMM");

    private final PhotoDao photoDao;
    private final DedupeService dedupeService;
    private final ObjectStorageService storage;
    private final RecallPopupService recallPopupService;
    /**
     * 家庭共享相册的两处落点（SPEC 2026-12-23b §二.4）：缩略图授权扩展与「删照片联动」。
     *
     * <p>只依赖 {@code FamilyDao}（不依赖 {@code FamilyService}）—— 反过来
     * {@code FamilyService} 要用本类的游标/视图工具，两个 Service 互相依赖会被 Spring 拒掉
     * （Boot 2.6+ 默认禁止循环引用）。</p>
     */
    private final FamilyDao familyDao;

    /**
     * 分享联删（SPEC 2026-12-23 §0.1-10）：删照片时**同一事务**删掉该照片的所有 {@code pr_share} 行。
     *
     * <p>同样只依赖 Dao（不依赖 {@code ShareService}）—— {@code ShareService} 反过来要用
     * 本类的滤镜展示口径，两个 Service 互相依赖会被 Spring 拒掉。其实本类只用到
     * {@code ShareService} 的一个 static 工具，天然没有循环，但保持与 {@link #familyDao} 一致的写法。</p>
     */
    private final ShareDao shareDao;

    /**
     * 冲印风格滤镜白名单（逗号分隔）。后端只认这一个配置项（SPEC 2026-12-22 §0 第 5 条）：
     * css 参数在前端，后端不存参数、不做渲染。
     */
    @Value("${recall.filters.allowed:vintage,cool,silver}")
    private String allowedFiltersRaw;

    /** 滤镜强度缺省值：{@code filterStrength} 未传 / 为 null 时按满分 100 落库（SPEC 2026-12-22 §0 第 1 条）。 */
    private static final int DEFAULT_FILTER_STRENGTH = 100;

    /** 强度非法时的统一文案（所有解析/范围失败都回这一句，不新增错误码，走 PARAM_INVALID 4001）。 */
    private static final String FILTER_STRENGTH_MESSAGE = "filterStrength 必须是 0..100 的整数";

    /**
     * 白名单缓存（NIT-1）：{@code recall.filters.allowed} 是启动期常量，
     * 没必要每次调用都 split + trim + 建 Set。由 {@link #initAllowedFilterIds()} 在
     * <b>@Value 注入完成后</b>算一次，之后每次校验只读这一个不可变集合。
     */
    private Set<String> allowedFilterIds;

    /** 启动算一次白名单（@PostConstruct 在所有依赖注入之后执行，此时 raw 已是配置值）。 */
    @PostConstruct
    void initAllowedFilterIds() {
        allowedFilterIds = computeAllowedFilterIds();
    }

    /* ---------------- 上传 ---------------- */

    /**
     * 保存一张缩略图（幂等：同哈希已存在直接返回已有 id，不重复落存储）。
     *
     * <p>{@code filterId / filterVersion / filterStrength} 是冲印风格（可选）：校验与归一规则见
     * {@link #normalizeFilter}，不合法直接 4001、<b>不写存储也不落库</b>；
     * {@code filterId} 为空 = 原片（三列 NULL），此时 {@code filterVersion / filterStrength} 一律忽略。
     * 滤镜只影响展示，<b>不改缩略图字节</b>，去重仍然只看 {@code fileHash / pHash}。</p>
     */
    public PhotoDtos.UploadResp saveThumb(long userId, String fileHash, String pHash, LocalDate shotDay,
                                          byte[] body, int width, int height,
                                          String devModel, String city,
                                          String filterId, Integer filterVersion, Integer filterStrength) {
        if (body == null || body.length == 0) {
            throw BizException.param("缩略图内容为空");
        }
        if (fileHash == null || fileHash.length() != 32) {
            throw BizException.param("fileHash 必须是 32 位十六进制");
        }
        if (pHash == null || pHash.length() != 16) {
            throw BizException.param("pHash 必须是 16 位十六进制");
        }
        LocalDate day = shotDay == null ? LocalDate.now() : shotDay;
        // 先校验滤镜（不合法就 4001，且此时还没写对象存储、没落库）
        FilterSetting filter = normalizeFilter(filterId, filterVersion, filterStrength);

        // 幂等 1：精确哈希已存在
        if (photoDao.existsByHash(userId, fileHash)) {
            log.info("[上传] 重复（精确）userId={} hash={}", userId, fileHash);
            throw BizException.param("这张照片已经导入过了");
        }
        // 幂等 2：感知哈希相似（连拍/压缩副本）
        Long similar = dedupeService.findSimilar(userId, pHash);
        if (similar != null) {
            throw BizException.param("这张和已导入的第 " + similar + " 张太像了，已跳过");
        }

        String key = "u/" + userId + "/" + day.format(MONTH) + "/" + fileHash + ".jpg";
        ObjectStorageService.StoredObject stored = storage.put(key, body);

        long photoId = photoDao.insert(userId, fileHash, pHash, day, stored.key(),
                (int) stored.size(), width, height, devModel, city,
                filter.filterId(), filter.filterVersion(), filter.filterStrength());

        log.info("[上传] 落库 userId={} photoId={} bytes={} key={}", userId, photoId, stored.size(), key);
        return new PhotoDtos.UploadResp(photoId, thumbUrl(photoId), (int) stored.size());
    }

    /**
     * App 端导入：客户端只把原图压成缩略图（plus.zip.compressImage）直接传上来，
     * 哈希（SHA-256 前 32 位）、感知哈希、去重与落库全部在这里做。
     *
     * <p>与 H5 的区别：H5 在本地算哈希后先 check 再传、命中重复一字节不传；
     * App 的 service 层没有 DOM/canvas，所以由服务端解码算哈希，重复的照片会浪费一次缩略图上传（约 150KB）。</p>
     *
     * <p>{@code filterId / filterVersion / filterStrength} 是冲印风格（可选），规则与 {@link #saveThumb} 完全一致；
     * 校验放在去重判定之前（不合法先 4001，不做无用的解码与哈希）。</p>
     */
    public ImportDtos.AppUploadResp appUpload(long userId, byte[] body, LocalDate shotDay,
                                              int width, int height, String devModel, String city,
                                              String filterId, Integer filterVersion, Integer filterStrength) {
        if (body == null || body.length == 0) {
            throw BizException.param("缩略图内容为空");
        }
        FilterSetting filter = normalizeFilter(filterId, filterVersion, filterStrength);
        String fileHash = ImageHashUtil.sha256Prefix32(body);
        String pHash = ImageHashUtil.boxHash(body);
        LocalDate day = shotDay == null ? LocalDate.now() : shotDay;

        if (photoDao.existsByHash(userId, fileHash)) {
            log.info("[App导入] 重复（精确）userId={} hash={}", userId, fileHash);
            return new ImportDtos.AppUploadResp("DUP_EXACT", null, null, null);
        }
        Long similar = dedupeService.findSimilar(userId, pHash);
        if (similar != null) {
            log.info("[App导入] 重复（相似）userId={} hash={} similar={}", userId, fileHash, similar);
            return new ImportDtos.AppUploadResp("DUP_SIMILAR", null, similar, null);
        }
        PhotoDtos.UploadResp saved = saveThumb(userId, fileHash, pHash, day, body, width, height,
                devModel, city, filter.filterId(), filter.filterVersion(), filter.filterStrength());
        return new ImportDtos.AppUploadResp("NEW", saved.photoId(), null, saved.thumbSize());
    }

    /* ---------------- 时间线 ---------------- */

    public PhotoDtos.TimelinePage timeline(long userId, String cursor, int size) {
        int pageSize = Math.max(1, Math.min(size, 60));
        CursorAnchor anchor = parseCursor(cursor);
        LocalDate cursorDay = anchor == null ? null : anchor.day();
        Long cursorId = anchor == null ? null : anchor.id();
        List<PhotoDao.PhotoRow> rows = photoDao.page(userId, cursorDay, cursorId, pageSize + 1);
        boolean hasMore = rows.size() > pageSize;
        if (hasMore) {
            rows = rows.subList(0, pageSize);
        }
        String next = hasMore ? encodeCursor(rows.get(rows.size() - 1)) : null;
        return new PhotoDtos.TimelinePage(rows.stream().map(this::toView).toList(), next, hasMore);
    }

    public PhotoDtos.YearsResp years(long userId) {
        List<PhotoDao.YearCount> raw = photoDao.years(userId);
        int total = raw.stream().mapToInt(PhotoDao.YearCount::count).sum();
        return new PhotoDtos.YearsResp(
                raw.stream().map(y -> new PhotoDtos.YearCount(y.year(), y.count())).toList(), total);
    }

    /* ---------------- 按地点回顾 ---------------- */

    /** 「未知地点」桶的展示名（key 是 {@link PhotoDao#UNKNOWN_KEY}）。 */
    private static final String UNKNOWN_LABEL = "未知地点";

    /**
     * 地点列表：按张数降序、lastDay 降序，「未知地点」固定排最后（即使它张数最多）。
     *
     * <p>为什么未知桶要钉在最后：那些照片是「定位失败 / 老照片」，不是用户记忆里的"去过的地方"，
     * 混在中间会让"我到底去过哪"这个列表变糊；但它又不能丢——用户的照片总得有入口能翻到，
     * 所以保留成列表末尾的兜底桶（SPEC 2026-12-17 §0 第 4 条）。</p>
     *
     * <p>不分页：一个用户去过的省市是几十条的量级，一次给全，前端也不用处理翻页。</p>
     */
    public PhotoDtos.PlaceListResp placeList(long userId) {
        List<PhotoDao.PlaceBucket> buckets = new ArrayList<>(photoDao.placeSummaries(userId));
        buckets.sort((a, b) -> {
            boolean aUnknown = PhotoDao.UNKNOWN_KEY.equals(a.key());
            boolean bUnknown = PhotoDao.UNKNOWN_KEY.equals(b.key());
            if (aUnknown != bUnknown) {
                return aUnknown ? 1 : -1;                       // 未知桶固定最后
            }
            int byCount = Integer.compare(b.count(), a.count());
            if (byCount != 0) {
                return byCount;                                 // 张数多的排前面
            }
            int byLastDay = compareLastDayDesc(a.lastDay(), b.lastDay());
            if (byLastDay != 0) {
                return byLastDay;                               // 最近去过的排前面
            }
            return a.key().compareTo(b.key());                  // 张数与日期都相同时按 key 定序，保证输出稳定
        });

        List<PhotoDtos.PlaceSummary> places = buckets.stream()
                .map(b -> new PhotoDtos.PlaceSummary(
                        b.key(),
                        PhotoDao.UNKNOWN_KEY.equals(b.key()) ? UNKNOWN_LABEL : b.key(),
                        b.count(),
                        b.firstDay() == null ? null : b.firstDay().format(DAY),
                        b.lastDay() == null ? null : b.lastDay().format(DAY),
                        b.coverPhotoId(),
                        b.coverFilterId(),
                        b.coverFilterVersion(),
                        filterStrengthForView(b.coverFilterId(), b.coverFilterStrength())))
                .toList();
        int totalPhotos = buckets.stream().mapToInt(PhotoDao.PlaceBucket::count).sum();
        return new PhotoDtos.PlaceListResp(places, places.size(), totalPhotos);
    }

    /**
     * 某地点的照片页：分页口径与 {@link #timeline} 完全一致
     * （shot_day DESC, id DESC；cursor = base64("yyyy-MM-dd|id")；size 默认 30、clamp 1..60），
     * 只是多一个地点筛选条件。
     *
     * <p>为什么要和时间线一致：前端「某地点」页复用时间线的按年分组、大图、删除逻辑，
     * 两个接口的分页/排序口径不同就得写两套 UI 逻辑。所以这里连"多取一条判 hasMore"的写法都照抄，
     * 而不是自己发明一套（encodeCursor/parseCursor/toView 也是直接复用）。</p>
     *
     * @param key 地点 key；缺失或只剩 0x20 空格按参数错误（4001）处理，不静默返回空列表
     */
    public PhotoDtos.TimelinePage placePhotos(long userId, String key, String cursor, int size) {
        // key 归一与 MySQL TRIM(city) 语义一致：只剥首尾 0x20 空格（不用 String.trim()/isBlank()，
        // 它们会吃掉 \t \n \u3000 等空白，使回传的 key 与聚合桶 key（TRIM(city)）不等价 → 查不到/串桶）
        String placeKey = trimSpaces(key);
        if (placeKey.isEmpty()) {
            throw BizException.param("缺少地点参数 key");
        }
        int pageSize = Math.max(1, Math.min(size, 60));
        CursorAnchor anchor = parseCursor(cursor);
        LocalDate cursorDay = anchor == null ? null : anchor.day();
        Long cursorId = anchor == null ? null : anchor.id();
        List<PhotoDao.PhotoRow> rows = photoDao.placePage(userId, placeKey, cursorDay, cursorId, pageSize + 1);
        boolean hasMore = rows.size() > pageSize;
        if (hasMore) {
            rows = rows.subList(0, pageSize);
        }
        String next = hasMore ? encodeCursor(rows.get(rows.size() - 1)) : null;
        return new PhotoDtos.TimelinePage(rows.stream().map(this::toView).toList(), next, hasMore);
    }

    /* ---------------- 那年今日 ---------------- */

    /** 按天看时一天最多返回多少张（个人相册足够；故意不做分页，UI 是横滑的整批）。 */
    private static final int DAY_LIMIT = 200;

    /**
     * 那年今日，按天整批给（2026-12-16 改）：
     * <ol>
     *   <li><b>往年同月同日</b>（可能有多年）→ 全部照片，yearsAgo = 最近那年的年份差；</li>
     *   <li>今天有照片（今天导入的）→ 今天全部照片，empty=false、yearsAgo=0（标题「今天」）；</li>
     *   <li>都没有 → 兜底到最近有照片的那一天，把<b>那一天</b>整批给回（empty=true + fallbackDay）。</li>
     * </ol>
     *
     * <p>修正前的两个毛病：① 每天只给 8 张，实际一天有 19 张也只看到 8 张；
     * ② 今天刚导入的照片被当成「今天没拍」的兜底（因为那年今日只查往年），文案和事实不符。</p>
     */
    public PhotoDtos.MemoryResp memory(long userId, LocalDate today) {
        // 0) 预计算物化读取（SPEC 2026-12-22 §0 第 7 条）：有当天行且取到照片就直接用，省掉实时跨年扫描。
        //    物化行缺失 / 解析不出来 / 照片全被删 → 返回 null，落到下面完全不变的实时三分支。
        List<PhotoDao.PhotoRow> materialized = materializedMemory(userId, today);
        if (materialized != null) {
            int yearsAgo = today.getYear() - materialized.get(0).shotDay().getYear();
            return new PhotoDtos.MemoryResp(false, null, yearsAgo,
                    materialized.stream().map(this::toView).toList());
        }
        // 1) 往年同月同日（可能有多年，从近到远）
        List<PhotoDao.PhotoRow> past = photoDao.sameDayPastYears(userId, today, DAY_LIMIT);
        if (!past.isEmpty()) {
            int yearsAgo = today.getYear() - past.get(0).shotDay().getYear();
            return new PhotoDtos.MemoryResp(false, null, yearsAgo,
                    past.stream().map(this::toView).toList());
        }
        // 2) 今天有照片：今天看今天（今天导入的照片 shot_day 就是今天）
        List<PhotoDao.PhotoRow> todayRows = photoDao.byDay(userId, today, DAY_LIMIT);
        if (!todayRows.isEmpty()) {
            return new PhotoDtos.MemoryResp(false, null, 0,
                    todayRows.stream().map(this::toView).toList());
        }
        // 3) 兜底：最近有照片的那一天，给这一天的整批
        LocalDate latestDay = photoDao.latestDay(userId);
        if (latestDay == null) {
            return new PhotoDtos.MemoryResp(true, null, 0, List.of());
        }
        List<PhotoDao.PhotoRow> latest = photoDao.byDay(userId, latestDay, DAY_LIMIT);
        return new PhotoDtos.MemoryResp(true, latestDay.format(DAY), 0,
                latest.stream().map(this::toView).toList());
    }

    /**
     * 读预计算结果（{@code pr_memory_push} 当天行）并还原成照片行；<b>不可用就返回 null</b>。
     *
     * <p>返回 null 的四种情况（都交给 {@link #memory} 回落到实时三分支）：
     * ① 没有当天行（Job 漏跑 / 启动补偿也没跑，或那天本来就没回忆所以没写行）；
     * ② {@code photo_ids} 解析不出任何 id（脏数据 / 空串）；
     * ③ 按 id 取照片后为空（照片全被删了 / 被判重复）；
     * ④ 读物化表本身出错（表不存在、DB 抖动）—— 物化只是读优化，<b>不能因此把 /api/memory/today 弄成 5000</b>。</p>
     *
     * <p>顺序：{@code byIds} 已按 {@code photo_ids} 的顺序重排（= 预计算时的 shot_day DESC, id DESC）；
     * 过滤（{@code deleted = 0 AND dup_of IS NULL}）在 SQL 里做，被删的照片自然从结果里消失，
     * 剩下的顺序不变。</p>
     */
    private List<PhotoDao.PhotoRow> materializedMemory(long userId, LocalDate today) {
        try {
            PhotoDao.MemoryPushRow row = photoDao.findMemoryPush(userId, today);
            if (row == null) {
                return null;
            }
            List<Long> ids = parsePhotoIds(row.photoIds());
            if (ids.isEmpty()) {
                return null;
            }
            List<PhotoDao.PhotoRow> rows = photoDao.byIds(userId, ids);
            if (rows.isEmpty() || rows.get(0).shotDay() == null) {
                return null;
            }
            log.debug("[回忆] 命中预计算 userId={} day={} photos={}", userId, today, rows.size());
            return rows;
        } catch (Exception e) {
            log.warn("[回忆] 预计算读取失败，回退实时查询: " + e.getMessage());
            return null;
        }
    }

    /**
     * 解析物化行里的 {@code photo_ids}（逗号分隔）：忽略空白与非法片段，<b>不抛异常</b>。
     *
     * <p>物化数据是内部写的，但要防手工改库 / 半截写入：一个解析不了的片段不应该让整天的回忆读不出来，
     * 大不了少一张（剩下的仍按原顺序给）。</p>
     */
    private List<Long> parsePhotoIds(String photoIds) {
        if (photoIds == null || photoIds.isBlank()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (String part : photoIds.split(",")) {
            // 脏数据（手工改库塞几千个 id）不该生成超长 IN (...)：按当天上限截断（CR NIT-2）。
            // photo_ids 是预计算写的，正常永远 <= MEMORY_PRECOMPUTE_LIMIT(20)，这里只是兜底。
            if (ids.size() >= DAY_LIMIT) {
                log.warn("[回忆] 物化 photo_ids 超过上限({})，已截断（多余 id 丢弃）", DAY_LIMIT);
                break;
            }
            String s = part.trim();
            if (s.isEmpty()) {
                continue;
            }
            try {
                ids.add(Long.parseLong(s));
            } catch (NumberFormatException e) {
                log.warn("[回忆] 物化 photo_ids 含非法片段，已忽略: {}", s);
            }
        }
        return ids;
    }

    /* ---------------- 回忆弹窗（每天最多一次，SPEC 2026-12-22） ---------------- */

    /**
     * 首页「那年今日」弹窗：判定有没有回忆 + 组织文案素材 + 用 Redis 占当天唯一的位。
     *
     * <ol>
     *   <li><b>只认「往年同月同日」</b>：{@link PhotoDao#sameDayPastYears} 为空就直接 {@code show=false}，
     *       <b>不占 Redis key</b>（今天刚导入的照片、兜底最近一天都不弹，不然「N 年前的今天」是假话）；</li>
     *   <li>取最近一年那批（结果按 shot_day DESC 排好，第一条就是最近的年份）算文案素材：
     *       {@code yearsAgo = 今天年 - latestYear}、{@code count = 该批张数}、
     *       {@code city = 该批里非空白城市的众数}（并列取先出现的，全空白为 null）；</li>
     *   <li>最后才 {@link RecallPopupService#tryClaim}：抢到位才 {@code show=true}。
     *       <b>顺序不能反</b> —— 先查再占，没回忆的用户不会白白消耗 key；
     *       Redis 异常时 tryClaim 返回 false（fail-closed），这里只回 {@code show=false}，不抛 5000。</li>
     * </ol>
     *
     * <p>口径只依赖实时查询，<b>不依赖预计算是否成功</b>（漏跑也不影响弹窗，见 SPEC §0 第 6 条）。</p>
     */
    public PhotoDtos.RecallPopupResp claimRecallPopup(long userId, LocalDate today) {
        // shot_day 在 schema 里是 NOT NULL；这里统一判一次空（CR NIT-1），后面的 latestYear 与 batch
        // 过滤都不再各自判，风格保持一致（全为 null 时等价于「没有往年同月同日回忆」）。
        List<PhotoDao.PhotoRow> past = photoDao.sameDayPastYears(userId, today, DAY_LIMIT).stream()
                .filter(r -> r.shotDay() != null)
                .toList();
        if (past.isEmpty()) {
            log.debug("[弹窗] 无往年同月同日回忆，不弹 userId={} day={}", userId, today);
            return new PhotoDtos.RecallPopupResp(false, null, null, 0);
        }
        int latestYear = past.get(0).shotDay().getYear();
        List<PhotoDao.PhotoRow> batch = past.stream()
                .filter(r -> r.shotDay().getYear() == latestYear)
                .toList();
        int yearsAgo = today.getYear() - latestYear;
        int count = batch.size();
        String city = modeCity(batch);
        if (!recallPopupService.tryClaim(userId, today)) {
            return new PhotoDtos.RecallPopupResp(false, null, null, 0);
        }
        log.info("[弹窗] 可弹 userId={} day={} yearsAgo={} city={} count={}",
                userId, today, yearsAgo, city, count);
        return new PhotoDtos.RecallPopupResp(true, yearsAgo, city, count);
    }

    /**
     * 该批照片里「非空白城市」的众数；并列取先出现的那个；全空白返回 null。
     *
     * <p>空白判定沿用 {@link #trimSpaces}（只剥 0x20，与 MySQL {@code TRIM(city)} / 地点桶口径一致）：
     * null、空串、只含空格都算空白，<b>不参与投票</b>；返回值是剥过空格的原文。</p>
     *
     * <p>用 {@link LinkedHashMap} 保序 + 严格大于比较，所以并列时天然取先出现的那个（结果确定，
     * 不依赖 hash 顺序）。</p>
     */
    private static String modeCity(List<PhotoDao.PhotoRow> rows) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (PhotoDao.PhotoRow r : rows) {
            String city = trimSpaces(r.city());
            if (city.isEmpty()) {
                continue;
            }
            counts.merge(city, 1, Integer::sum);
        }
        String best = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestCount) {
                best = e.getKey();
                bestCount = e.getValue();
            }
        }
        return best;
    }

    /* ---------------- 那年今日预计算（pr_memory_push 物化，SPEC 2026-12-22 §一.5） ---------------- */

    /** 物化行里最多存多少张（与表注释、SPEC §0 第 5 条一致）。 */
    private static final int MEMORY_PRECOMPUTE_LIMIT = 20;

    /**
     * {@code pr_memory_push.years} 的列宽（{@code VARCHAR(50)}，见 schema.sql）。
     *
     * <p>去重年份按升序逗号拼接，11 个不同年份就是 54 字符，写进去在 MySQL 严格模式下是
     * {@code Data too long} → 整行写不进、该用户当天永远没有物化行（CR MINOR-2）。
     * 所以拼接时按这个长度上限收敛，超出的年份丢掉并 warn（不改表结构 / 不改 DDL）。</p>
     */
    private static final int MEMORY_YEARS_MAX_LEN = 50;

    /** 活跃窗口：{@code last_open >= day - 30 天}（见 {@link PhotoDao#activeUserIds}）。 */
    private static final int MEMORY_ACTIVE_WINDOW_DAYS = 30;

    /**
     * 为某天算一遍所有活跃用户的「那年今日」并写进 {@code pr_memory_push}（幂等）。
     *
     * <p>口径（SPEC §0 第 5 条）：对每个活跃用户算 {@code sameDayPastYears(userId, day, 20)} ——</p>
     * <ul>
     *   <li>空 → <b>跳过、不写行</b>（那天没有回忆的用户在物化表里就没有记录，
     *       读路径查不到行会落回实时逻辑，语义不变）；</li>
     *   <li>否则 {@code photo_ids} = 按查询顺序（shot_day DESC, id DESC）逗号拼接，上限 20；
     *       {@code years} = 去重年份升序逗号拼接（如 {@code 2019,2022}）；</li>
     *   <li>{@code upsertMemoryPush}：唯一键 {@code (user_id, day)} 幂等，重算只覆盖这两列，
     *       <b>{@code pushed_at} 不动</b>（推送标记不被预计算顺手改掉）。</li>
     * </ul>
     *
     * <p>单个用户失败（DB 抖动、脏数据）只记 warn 继续下一个：定时 Job / 启动补偿跑一半挂掉的话，
     * 后面所有用户当天都没有物化行，损失比「少一个用户」大得多。整个方法的异常（比如
     * {@code activeUserIds} 就炸了）往上层抛，由 Job / admin 接口去记日志或报错。</p>
     *
     * @return {@code {day, activeUsers, written}}：参与计算的活跃用户数、实际写入/更新的行数
     */
    public PhotoDtos.MemoryComputeResp computeMemoryForDay(LocalDate day) {
        List<Long> active = photoDao.activeUserIds(day, MEMORY_ACTIVE_WINDOW_DAYS);
        String dayStr = day.format(DateTimeFormatter.ISO_LOCAL_DATE);
        int written = 0;
        for (Long userId : active) {
            try {
                List<PhotoDao.PhotoRow> rows =
                        photoDao.sameDayPastYears(userId, day, MEMORY_PRECOMPUTE_LIMIT);
                if (rows.isEmpty()) {
                    continue;
                }
                String photoIds = rows.stream()
                        .map(r -> String.valueOf(r.id()))
                        .collect(Collectors.joining(","));
                String years = joinYearsWithinLimit(rows, userId, dayStr);
                photoDao.upsertMemoryPush(userId, day, photoIds, years);
                written++;
            } catch (Exception e) {
                log.warn("[预计算] 单用户失败 userId={} day={} msg={}", userId, dayStr, e.getMessage());
            }
        }
        log.info("[预计算] day={} active={} written={}", dayStr, active.size(), written);
        return new PhotoDtos.MemoryComputeResp(dayStr, active.size(), written);
    }

    /**
     * 把这批照片的年份<b>去重、升序</b>后逗号拼接，结果保证不超过
     * {@link #MEMORY_YEARS_MAX_LEN}（{@code years} 列宽 50）。
     *
     * <p>按年份升序累加，只收录「拼进去之后总长度仍 ≤ 50」的年份；被丢掉的年份不再参与拼接，
     * 并在该用户被丢弃时打<b>一次</b> warn（带 userId / day / 被丢弃的年份），便于事后发现
     * 「某个用户在同一天有十几年回忆」这种数据。物化行的用途是加速读路径（读不到就回落实时），
     * 所以宁可丢掉靠后的年份也要让这一行能写进去，不能因此整行插入失败。</p>
     */
    private static String joinYearsWithinLimit(List<PhotoDao.PhotoRow> rows, long userId, String dayStr) {
        List<Integer> years = rows.stream()
                .filter(r -> r.shotDay() != null)
                .map(r -> r.shotDay().getYear())
                .distinct()
                .sorted()
                .toList();
        StringBuilder sb = new StringBuilder();
        List<Integer> dropped = new ArrayList<>();
        for (Integer year : years) {
            String token = String.valueOf(year);
            // 非第一个年份要多占一个逗号
            int need = token.length() + (sb.length() == 0 ? 0 : 1);
            if (sb.length() + need > MEMORY_YEARS_MAX_LEN) {
                dropped.add(year);
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(token);
        }
        if (!dropped.isEmpty()) {
            log.warn("[预计算] years 超过列宽({})，已丢弃靠后的年份 userId={} day={} dropped={}",
                    MEMORY_YEARS_MAX_LEN, userId, dayStr, dropped);
        }
        return sb.toString();
    }

    /* ---------------- 缩略图 ---------------- */

    /**
     * 取缩略图字节（可见性 = ① 我是照片所有者，或 ② 我是家庭成员且照片在该家庭的某个共享相册里）。
     *
     * <p>顺序不能反：先走<b>原来的</b>「自己的照片」查询（{@code findById}，按 {@code user_id}
     * 过滤），命中就直接返回 —— 私人照片的口径一行没变；查不到时再看共享授权
     * （{@link FamilyDao#canViewPhoto}：{@code pr_album_photo → pr_album → pr_family_member}
     * 且照片是活的），授权通过后按 id 取行（{@link PhotoDao#findByIdAny}，同样要求
     * {@code deleted = 0 AND dup_of IS NULL}）。</p>
     *
     * <p>两条都不成立 → 返回 {@code null}，由 Controller 回 <b>HTTP 404</b>
     * （不泄露存在性）。移除相册关联 / 退出家庭后这里立刻查不到 → 马上回到 404。</p>
     */
    public byte[] thumb(long userId, long photoId) {
        PhotoDao.PhotoRow row = photoDao.findById(userId, photoId);
        if (row == null) {
            // 不是我的照片：只有当「我是某家庭成员 且 照片在这个家庭的某个相册里」才放行
            if (!familyDao.canViewPhoto(userId, photoId)) {
                return null;
            }
            row = photoDao.findByIdAny(photoId);
            if (row == null) {
                return null;
            }
        }
        return storage.get(row.thumbKey());
    }

    /* ---------------- 删除（单张） ---------------- */

    /**
     * 删除一张照片：物理删行 + 清 pHash 桶 + 计数减 1 + 删对象存储文件。
     *
     * <p>物理删的理由见 {@link com.ysj.photorecall.dao.PhotoDao#deletePhoto}：
     * 软删会占住唯一索引 (user_id, file_hash)，导致同一张图删了之后再也导不回来（实测 5000）。
     * 第一版没有回收站，所以"删了就真删"，不留假状态。</p>
     *
     * <p>家庭共享相册联动（SPEC §0.1-18）：照片被删时<b>同时删掉它在 {@code pr_album_photo}
     * 里的所有关联</b>（{@link FamilyDao#deleteAlbumPhotoByPhotoId}）。不删的话相册里会残留
     * 指向已删照片的关联：相册时间线少一条、但相册的 count 还把它算着。
     * 本方法 {@code @Transactional} 把「删照片行 + 清关联」包在同一个事务里，
     * 原有行为（物理删 + 清 pHash 桶 + 计数减 1 + 删对象存储文件）一步没变。</p>
     */
    @Transactional
    public void delete(long userId, long photoId) {
        PhotoDao.PhotoRow row = photoDao.findById(userId, photoId);
        if (row == null) {
            throw new BizException(com.ysj.photorecall.common.ErrorCode.PARAM_INVALID, "照片不存在");
        }
        int affected = photoDao.deletePhoto(userId, photoId);
        if (affected == 0) {
            throw new BizException(com.ysj.photorecall.common.ErrorCode.PARAM_INVALID, "照片不存在");
        }
        // 同事务：清掉这张照片在所有共享相册里的关联（照片行本身已经删了）
        int unlinked = familyDao.deleteAlbumPhotoByPhotoId(photoId);
        // 同事务：删掉这张照片的所有分享（含已撤销 / 已过期的历史行，SPEC 2026-12-23 §0.1-10）。
        // 不删的话「我的分享」会指向已删照片，公开链接还可能拿不到图（应立刻变成「已失效」）
        int unshared = shareDao.deleteByPhotoId(photoId);
        try {
            storage.delete(row.thumbKey());
        } catch (Exception e) {
            // 文件删失败不回滚：用户视角已经删掉了，孤儿文件由后续清理任务兜底
            log.warn("[删除] 存储文件删除失败（已软删）key={}", row.thumbKey(), e);
        }
        log.info("[删除] userId={} photoId={} day={} unlinkedAlbumPhotos={} deletedShares={}",
                userId, photoId, row.shotDay(), unlinked, unshared);
    }

    /* ---------------- 冲印风格滤镜（非破坏性，SPEC 2026-12-22） ---------------- */

    /**
     * 改一张照片的冲印风格：只改 {@code filter_id / filter_version / filter_strength} 三列，
     * <b>缩略图字节不动</b>、{@code file_hash/phash} 不重算，所以去重、计数、排序口径全不受影响。
     *
     * <p>入参归一（见 {@link #normalizeFilter}）：</p>
     * <ol>
     *   <li>{@code filterId} 为 null / 空白 → 清成原片（三列写 NULL，version 与 strength 忽略）；</li>
     *   <li>否则 {@code filterId} 必须在白名单（{@code recall.filters.allowed}）里，
     *       {@code filterVersion} 必须是 1..255 的整数、{@code filterStrength} 必须是 0..100 的整数
     *       （缺省/null = 100），否则 4001；</li>
     *   <li>{@code dao.updateFilter} 返回 0 → 抛与 {@link #delete} 完全一致的
     *       「照片不存在」（{@code PARAM_INVALID} / 4001），不新增错误码：别人的照片、不存在的 id、
     *       已删的 id 都落到这里。</li>
     * </ol>
     *
     * <p>幂等：同值重复 PUT 仍然返回 code=0（MySQL 驱动默认 {@code useAffectedRows=false}，
     * 影响行数是「匹配行数」，值没变也返回 1）；只改 strength（同 id/version）同样落库。</p>
     */
    public PhotoDtos.PhotoFilterResp setFilter(long userId, long photoId, String filterId,
                                               Integer filterVersion, Integer filterStrength) {
        FilterSetting target = normalizeFilter(filterId, filterVersion, filterStrength);
        int affected = photoDao.updateFilter(userId, photoId,
                target.filterId(), target.filterVersion(), target.filterStrength());
        if (affected == 0) {
            throw new BizException(com.ysj.photorecall.common.ErrorCode.PARAM_INVALID, "照片不存在");
        }
        log.info("[滤镜] userId={} photoId={} filterId={} version={} strength={}",
                userId, photoId, target.filterId(), target.filterVersion(), target.filterStrength());
        return new PhotoDtos.PhotoFilterResp(photoId, target.filterId(),
                target.filterVersion(), target.filterStrength());
    }

    /* ---------------- 内部 ---------------- */

    private PhotoDtos.PhotoView toView(PhotoDao.PhotoRow r) {
        // ownerId / ownerName 传 null：个人接口（/api/timeline、地点、回忆…）的响应里
        // 这两个字段在 non_null 下自然省略 —— 既有响应一个字段都没多。
        return toAlbumView(r, null, null);
    }

    /**
     * 相册时间线用的视图：字段与 {@link #toView} 完全一致，<b>多了作者</b>
     * （{@code ownerId / ownerName}，SPEC §0.3）。共用一个方法保证两种视图永远同口径。
     *
     * <p>package-private：{@code FamilyService} 在同一个包里直接调用它。</p>
     */
    PhotoDtos.PhotoView toAlbumView(PhotoDao.PhotoRow r, Long ownerId, String ownerName) {
        return new PhotoDtos.PhotoView(
                r.id(),
                r.shotDay() == null ? null : r.shotDay().format(DAY),
                r.city(), r.devModel(), thumbUrl(r.id()),
                r.filterId(), r.filterVersion(),
                filterStrengthForView(r.filterId(), r.filterStrength()),
                ownerId, ownerName);
    }

    /**
     * 展示口径的滤镜强度（{@code PhotoView} 与 {@code PlaceSummary} 共用这一条规则）：
     * <ul>
     *   <li>原片（{@code filterId == null}）→ {@code null}（{@code non_null} 下 JSON 省略该字段）；</li>
     *   <li>有滤镜但库里 {@code filter_strength} 为 {@code NULL}（存量行 / 老接口写的）→ <b>100</b>（默认满强度）；</li>
     *   <li>否则原值（<b>0 是合法强度</b>，不能当缺省处理）。</li>
     * </ul>
     */
    static Integer filterStrengthForView(String filterId, Integer filterStrength) {
        if (filterId == null) {
            return null;
        }
        return filterStrength == null ? 100 : filterStrength;
    }

    private String thumbUrl(long photoId) {
        return "/api/photo/" + photoId + "/thumb";
    }

    /**
     * 滤镜入参的归一 + 校验：{@code PUT /api/photo/{id}/filter} 与两条上传路径共用这一份规则，
     * 避免三处各写一遍导致口径漂移。
     *
     * <p>大小写：{@code filterId} 先 trim 再转小写后进白名单比对，落库也存小写（{@code "Silver"} → {@code "silver"}）；
     * 白名单同样按小写归一，所以比对是大小写不敏感的。{@code filterId} 为 null / 空白 = 清成原片，
     * 此时 {@code filterVersion / filterStrength} 直接忽略（传了不校验、不落库，三列一起写 NULL）。</p>
     *
     * <p>强度（SPEC 2026-12-22 第 2 批 §0 第 4 条）：{@code null} = 未传 → <b>100</b>（默认满强度）；
     * 给了就必须是 0..100 的整数（数值的解析与范围校验在 {@link #parseFilterStrength}，
     * 这里再兜一次范围，保证写进 {@code TINYINT UNSIGNED} 列的值一定在 0..100，
     * 否则越界值会变成 5000 而不是 4001）。{@code 0} 是合法强度（视觉等于原片，但保留所选滤镜）。</p>
     */
    private FilterSetting normalizeFilter(String filterId, Integer filterVersion, Integer filterStrength) {
        if (filterId == null || filterId.isBlank()) {
            return new FilterSetting(null, null, null);
        }
        String id = filterId.trim().toLowerCase(Locale.ROOT);
        if (!allowedFilterIds().contains(id)) {
            // 文案里只回显前 32 个字符（NIT-2）：用户输入可能极长，不原样回吐整串
            String shown = filterId.length() > 32 ? filterId.substring(0, 32) + "…" : filterId;
            throw BizException.param("不支持的滤镜：" + shown);
        }
        if (filterVersion == null || filterVersion < 1 || filterVersion > 255) {
            throw BizException.param("filterVersion 必须是 1..255 的整数");
        }
        if (filterStrength == null) {
            return new FilterSetting(id, filterVersion, DEFAULT_FILTER_STRENGTH);
        }
        if (filterStrength < 0 || filterStrength > 100) {
            throw BizException.param(FILTER_STRENGTH_MESSAGE);
        }
        return new FilterSetting(id, filterVersion, filterStrength);
    }

    /**
     * 取白名单（启动时算好的缓存，内容等价于：application.yml 的
     * {@code recall.filters.allowed} 按逗号拆 + trim + 小写，去空项、保序去重）。
     *
     * <p>{@code ids == null} 只可能出现在「没经过 Spring 容器、直接 new 出来」的场景（单测），
     * 那时按需补算一次再缓存，不进热路径。</p>
     */
    private Set<String> allowedFilterIds() {
        Set<String> ids = allowedFilterIds;
        if (ids == null) {
            ids = computeAllowedFilterIds();
            allowedFilterIds = ids;
        }
        return ids;
    }

    /** 真正做拆分的那一次计算；只在 {@link #initAllowedFilterIds()} 里跑（正常启动就一次）。 */
    private Set<String> computeAllowedFilterIds() {
        Set<String> ids = new LinkedHashSet<>();
        if (allowedFiltersRaw != null) {
            for (String part : allowedFiltersRaw.split(",")) {
                String id = part.trim().toLowerCase(Locale.ROOT);
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            }
        }
        // 不可变：缓存一旦发布就不再改，避免调用方（或后续代码）误改到共享集合
        return Collections.unmodifiableSet(ids);
    }

    /**
     * 把请求里的 {@code filterVersion} 归一成 Integer —— JSON 里可能是数字、表单里只能是字符串。
     *
     * <p>{@code null} / 空串 → {@code null}（= 未传，交给 {@link #normalizeFilter} 按「缺 version」判）；
     * 数字或纯数字字符串 → Integer；其它（{@code "abc"}、{@code 1.5}、布尔、对象）→ 4001。
     * 范围（1..255）不在这里判，统一由 {@link #normalizeFilter} 判，保证「清空时 version 被忽略」。
     * 上界 255 来自列类型 {@code pr_photo.filter_version TINYINT UNSIGNED}（上限 255）：
     * 校验必须窄于等于列宽，否则越界值活到写库阶段会变成 5000 而不是 4001。</p>
     */
    public static Integer parseFilterVersion(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Integer i) {
            return i;
        }
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)
                    || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                throw BizException.param("filterVersion 必须是 1..255 的整数");
            }
            return (int) d;
        }
        if (raw instanceof String s) {
            String t = s.trim();
            if (t.isEmpty()) {
                return null;
            }
            try {
                return Integer.valueOf(t);
            } catch (NumberFormatException e) {
                throw BizException.param("filterVersion 必须是 1..255 的整数");
            }
        }
        throw BizException.param("filterVersion 必须是 1..255 的整数");
    }

    /**
     * 把请求里的 {@code filterStrength} 归一成 Integer —— 与 {@link #parseFilterVersion} 同一套解析口径
     * （JSON 里可能是数字，表单里只能是字符串）。
     *
     * <p>接受：{@code null} / 空白串 → {@code null}（= 未传，交给 {@link #normalizeFilter} 按 100 兜底）；
     * 整数数值（{@code 60}、{@code 50L}）与整数值浮点（{@code 50.0}，但 {@code 1.5} 不行）；
     * 整数字符串（{@code "50"}、{@code " 50 "}）。<br>
     * 拒绝（一律 4001「filterStrength 必须是 0..100 的整数」）：越界（{@code -1}、{@code 101}）、
     * 小数（{@code 1.5}）、非数字串（{@code "abc"}）、布尔（{@code true/false}）、对象/数组等。
     * 范围（0..100）也在这里判：强度不像 version 那样有「清空时忽略」的语义分叉 —— 控制器只在
     * {@code filterId} 非空时才调本方法，清空路径根本不会走到这里。</p>
     *
     * <p>上界 100 与列类型 {@code pr_photo.filter_strength TINYINT UNSIGNED} 的上限 255 之间留了余量：
     * 校验必须窄于等于列宽，否则越界值活到写库阶段会变成 5000 而不是 4001。</p>
     */
    public static Integer parseFilterStrength(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d) || d < 0 || d > 100) {
                throw BizException.param(FILTER_STRENGTH_MESSAGE);
            }
            return (int) d;
        }
        if (raw instanceof String s) {
            String t = s.trim();
            if (t.isEmpty()) {
                return null;
            }
            int value;
            try {
                value = Integer.parseInt(t);
            } catch (NumberFormatException e) {
                throw BizException.param(FILTER_STRENGTH_MESSAGE);
            }
            if (value < 0 || value > 100) {
                throw BizException.param(FILTER_STRENGTH_MESSAGE);
            }
            return value;
        }
        // 布尔 / 对象 / 数组等：都不是合法强度
        throw BizException.param(FILTER_STRENGTH_MESSAGE);
    }

    /** 归一后的滤镜设置；清成原片时三个字段都是 null。 */
    private record FilterSetting(String filterId, Integer filterVersion, Integer filterStrength) {
    }

    private String encodeCursor(PhotoDao.PhotoRow row) {
        return encodeCursor(row.shotDay(), row.id());
    }

    /**
     * 游标编码 {@code base64("yyyy-MM-dd|id")}（按 shot_day + id）。
     *
     * <p>package-private：{@code FamilyService.albumTimeline} 用同一份实现 —— 相册时间线的
     * 游标口径必须与 {@code /api/timeline} 完全一致，不能各写一套。</p>
     */
    String encodeCursor(LocalDate day, long id) {
        String raw = day.format(DAY) + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes());
    }

    /** 解析后的游标锚点：shot_day + id（分页谓词严格小于该锚点）。package-private 同 {@link #encodeCursor}。 */
    record CursorAnchor(LocalDate day, long id) {
    }

    /**
     * 解析游标 {@code base64("yyyy-MM-dd|id")}；空游标表示第一页，返回 null。
     *
     * <p>解 base64、切段、解析日期和 id 全部在同一个 try 里：只要 cursor 不是合法游标，
     * 一律 {@code BizException.param("分页游标非法")}（code=4001）。
     * 原来只把「解 base64 + 切段」放进了 try，「日期/数字解析」落在 try 外面，
     * 像 {@code base64("2019-13-99|1")}、{@code base64("abc|1")} 这种「结构对但内容非法」的游标会抛
     * DateTimeParseException / NumberFormatException 冒到全局处理器，返回 code=5000（服务异常）而不是参数错误。
     * {@code /api/timeline} 与 {@code /api/place/photos} 共用本方法，两处行为一致。</p>
     */
    CursorAnchor parseCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor));
            String[] parts = raw.split("\\|");
            if (parts.length != 2) {
                throw new IllegalArgumentException("游标格式不对");
            }
            return new CursorAnchor(LocalDate.parse(parts[0], DAY), Long.parseLong(parts[1]));
        } catch (Exception e) {
            throw BizException.param("分页游标非法");
        }
    }

    /**
     * 只剥首尾 0x20 空格，与 MySQL {@code TRIM(city)} 语义一致。
     *
     * <p>不能用 {@code String.trim()}（去 <= 0x20，含 \t \n \r）或 {@code isBlank()}（还认 \u3000 等）：
     * 聚合桶 key 是 SQL 侧 {@code TRIM(city)} 的结果（只去 0x20），
     * 若这里多剥了 \t 之类的字符，前端回传的 key 就查不到桶里的照片（甚至串到另一个桶）。</p>
     *
     * @return 非 null（入参为 null 时返回空串）
     */
    private static String trimSpaces(String s) {
        if (s == null) {
            return "";
        }
        int start = 0;
        int end = s.length();
        while (start < end && s.charAt(start) == ' ') {
            start++;
        }
        while (end > start && s.charAt(end - 1) == ' ') {
            end--;
        }
        return s.substring(start, end);
    }

    /**
     * lastDay 降序比较（最近去过的排前面）；null 视为最旧、排在有日期之后。
     * 两者都为 null 时返回 0，交给调用方按 key 兜底定序，保证排序确定性。
     */
    private static int compareLastDayDesc(LocalDate a, LocalDate b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return 1;
        }
        if (b == null) {
            return -1;
        }
        return b.compareTo(a);
    }
}
