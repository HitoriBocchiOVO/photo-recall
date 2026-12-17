package com.ysj.photorecall.dto;

import java.util.List;

/**
 * 读接口的返回体。缩略图一律给"经服务端中转的路径"，不暴露对象存储地址
 * （换存储/换域名时前端零改动）。
 */
public final class PhotoDtos {

    private PhotoDtos() {
    }

    public record DeviceResp(long userId, String token) {
    }

    /** 一张照片的最小展示信息。 */
    public record PhotoView(
            long id,
            String day,        // yyyy-MM-dd
            String city,
            String devModel,
            String thumbUrl    // /api/photo/{id}/thumb
    ) {
    }

    public record TimelinePage(List<PhotoView> items, String nextCursor, boolean hasMore) {
    }

    /**
     * 一个地点桶（按地点回顾，口径见 SPEC 2026-12-17 §0）。
     *
     * <p>地点 = 导入时定位到的省市标签（{@code pr_photo.city}），不是拍摄地。
     * 普通地点 {@code key} 与 {@code label} 相同（都是 TRIM 后的原文）；
     * 「未知地点」桶 {@code key="__unknown__"}、{@code label="未知地点"}，且只有一个。</p>
     *
     * <p>单独给 {@code coverPhotoId} 而不是复用 {@code PhotoView}：列表页只要一张封面的 id 拼
     * {@code /api/photo/{id}/thumb}，不需要把整张照片的字段搬过来。</p>
     */
    public record PlaceSummary(
            String key,
            String label,
            int count,
            String firstDay,        // yyyy-MM-dd，该桶 MIN(shot_day)
            String lastDay,         // yyyy-MM-dd，该桶 MAX(shot_day)
            long coverPhotoId       // 该桶最新一张（shot_day DESC, id DESC 的第一张）
    ) {
    }

    /** 地点列表。{@code total} = 桶数（含未知桶）；{@code totalPhotos} = 所有桶 count 之和。 */
    public record PlaceListResp(List<PlaceSummary> places, int total, int totalPhotos) {
    }

    public record YearCount(int year, int count) {
    }

    public record YearsResp(List<YearCount> years, int total) {
    }

    public record MemoryResp(
            boolean empty,          // true = 今天没有回忆，下面是兜底内容
            String fallbackDay,     // 兜底时说明"给你看的是哪天"
            int yearsAgo,           // 主卡片是几年前的（0 表示兜底）
            List<PhotoView> items
    ) {
    }

    public record UploadResp(long photoId, String thumbUrl, int thumbSize) {
    }
}
