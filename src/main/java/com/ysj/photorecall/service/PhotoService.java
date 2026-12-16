package com.ysj.photorecall.service;

import com.ysj.photorecall.config.ObjectStorageService;
import com.ysj.photorecall.dao.PhotoDao;
import com.ysj.photorecall.dto.ImportDtos;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.common.BizException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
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
        LocalDate cursorDay = null;
        Long cursorId = null;
        if (cursor != null && !cursor.isBlank()) {
            String[] parts = decodeCursor(cursor);
            cursorDay = LocalDate.parse(parts[0], DAY);
            cursorId = Long.parseLong(parts[1]);
        }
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

    private String[] decodeCursor(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor));
            String[] parts = raw.split("\\|");
            if (parts.length != 2) {
                throw new IllegalArgumentException("游标格式不对");
            }
            return parts;
        } catch (Exception e) {
            throw BizException.param("分页游标非法");
        }
    }
}
