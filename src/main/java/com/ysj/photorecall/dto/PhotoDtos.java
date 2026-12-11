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
