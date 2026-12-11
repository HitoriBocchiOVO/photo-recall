package com.ysj.photorecall.service;

import com.ysj.photorecall.config.ObjectStorageService;
import com.ysj.photorecall.dao.PhotoDao;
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

    public PhotoDtos.MemoryResp memory(long userId, LocalDate today) {
        List<PhotoDao.PhotoRow> hits = photoDao.sameDayPastYears(userId, today, 8);
        if (!hits.isEmpty()) {
            int yearsAgo = today.getYear() - hits.get(0).shotDay().getYear();
            return new PhotoDtos.MemoryResp(false, null, yearsAgo,
                    hits.stream().map(this::toView).toList());
        }
        // 兜底：不做"暂无数据"空页，顺延到最近有照片的一天
        List<PhotoDao.PhotoRow> latest = photoDao.latest(userId, 8);
        String fallbackDay = latest.isEmpty() ? null : latest.get(0).shotDay().format(DAY);
        return new PhotoDtos.MemoryResp(true, fallbackDay, 0,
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
