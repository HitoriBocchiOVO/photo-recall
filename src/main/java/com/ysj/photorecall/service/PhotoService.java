package com.ysj.photorecall.service;

import com.ysj.photorecall.config.ObjectStorageService;
import com.ysj.photorecall.dao.PhotoDao;
import com.ysj.photorecall.dto.ImportDtos;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.common.BizException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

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

    /* ---------------- 上传 ---------------- */

    /**
     * 保存一张缩略图（幂等：同哈希已存在直接返回已有 id，不重复落存储）。
     */
    public PhotoDtos.UploadResp saveThumb(long userId, String fileHash, String pHash, LocalDate shotDay,
                                          byte[] body, int width, int height,
                                          String devModel, String city) {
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
                (int) stored.size(), width, height, devModel, city);

        log.info("[上传] 落库 userId={} photoId={} bytes={} key={}", userId, photoId, stored.size(), key);
        return new PhotoDtos.UploadResp(photoId, thumbUrl(photoId), (int) stored.size());
    }

    /**
     * App 端导入：客户端只把原图压成缩略图（plus.zip.compressImage）直接传上来，
     * 哈希（SHA-256 前 32 位）、感知哈希、去重与落库全部在这里做。
     *
     * <p>与 H5 的区别：H5 在本地算哈希后先 check 再传、命中重复一字节不传；
     * App 的 service 层没有 DOM/canvas，所以由服务端解码算哈希，重复的照片会浪费一次缩略图上传（约 150KB）。</p>
     */
    public ImportDtos.AppUploadResp appUpload(long userId, byte[] body, LocalDate shotDay,
                                              int width, int height, String devModel, String city) {
        if (body == null || body.length == 0) {
            throw BizException.param("缩略图内容为空");
        }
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
        PhotoDtos.UploadResp saved = saveThumb(userId, fileHash, pHash, day, body, width, height, devModel, city);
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
                        b.coverPhotoId()))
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

    /* ---------------- 缩略图 ---------------- */

    public byte[] thumb(long userId, long photoId) {
        PhotoDao.PhotoRow row = photoDao.findById(userId, photoId);
        if (row == null) {
            return null;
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
     */
    public void delete(long userId, long photoId) {
        PhotoDao.PhotoRow row = photoDao.findById(userId, photoId);
        if (row == null) {
            throw new BizException(com.ysj.photorecall.common.ErrorCode.PARAM_INVALID, "照片不存在");
        }
        int affected = photoDao.deletePhoto(userId, photoId);
        if (affected == 0) {
            throw new BizException(com.ysj.photorecall.common.ErrorCode.PARAM_INVALID, "照片不存在");
        }
        try {
            storage.delete(row.thumbKey());
        } catch (Exception e) {
            // 文件删失败不回滚：用户视角已经删掉了，孤儿文件由后续清理任务兜底
            log.warn("[删除] 存储文件删除失败（已软删）key={}", row.thumbKey(), e);
        }
        log.info("[删除] userId={} photoId={} day={}", userId, photoId, row.shotDay());
    }

    /* ---------------- 内部 ---------------- */

    private PhotoDtos.PhotoView toView(PhotoDao.PhotoRow r) {
        return new PhotoDtos.PhotoView(
                r.id(),
                r.shotDay() == null ? null : r.shotDay().format(DAY),
                r.city(), r.devModel(), thumbUrl(r.id()));
    }

    private String thumbUrl(long photoId) {
        return "/api/photo/" + photoId + "/thumb";
    }

    private String encodeCursor(PhotoDao.PhotoRow row) {
        String raw = row.shotDay().format(DAY) + "|" + row.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes());
    }

    /** 解析后的游标锚点：shot_day + id（分页谓词严格小于该锚点）。 */
    private record CursorAnchor(LocalDate day, long id) {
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
    private CursorAnchor parseCursor(String cursor) {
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
