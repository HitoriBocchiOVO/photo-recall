package com.ysj.photorecall.service;

import com.ysj.photorecall.dao.PhotoDao;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 相似去重：pHash 分段桶 + 汉明距离。
 *
 * <p>为什么分段：64bit 全表两两比对是 O(n²)（见决策 D-002）。把 64bit 拆成 4 段 16bit，
 * 完全相同的图四段必然全等、轻微改动的图通常至少有一段相等，因此按段取候选池，
 * 只在池内算汉明距离。代价：会漏判跨桶的相似对（可接受 —— 漏判只是多显示一张）。</p>
 */
@Service
@RequiredArgsConstructor
public class DedupeService {

    private final PhotoDao photoDao;

    /** 汉明距离阈值：<= 该值判为相似（经验值 8，后续用真实样本调）。 */
    @Value("${recall.dedupe.similar-threshold:8}")
    private int threshold;

    /** 单个桶最多取多少候选，防止极端情况下退化成全表扫。 */
    @Value("${recall.dedupe.bucket-limit:200}")
    private int bucketLimit;

    /**
     * 查找相似的已有照片。
     *
     * @return 命中则返回已有照片 id，未命中返回 null
     */
    public Long findSimilar(long userId, String phashHex) {
        if (phashHex == null || phashHex.length() != 16) {
            return null;
        }
        long target = Long.parseUnsignedLong(phashHex, 16);

        // 四段候选合并去重（同一张图可能四段都命中，LinkedHashMap 顺带保序去重）
        Map<Long, String> candidates = new LinkedHashMap<>();
        for (int part = 0; part < 4; part++) {
            int seg = (int) Long.parseLong(phashHex.substring(part * 4, part * 4 + 4), 16);
            for (PhotoDao.Candidate c : photoDao.candidatesInBucket(userId, part, (short) seg, bucketLimit)) {
                candidates.putIfAbsent(c.id(), c.phash());
            }
            if (candidates.size() >= bucketLimit) {
                break;
            }
        }

        for (Map.Entry<Long, String> e : candidates.entrySet()) {
            String other = e.getValue();
            if (other == null || other.length() != 16) {
                continue;
            }
            long bits = Long.parseUnsignedLong(other, 16);
            if (Long.bitCount(target ^ bits) <= threshold) {
                return e.getKey();
            }
        }
        return null;
    }
}
