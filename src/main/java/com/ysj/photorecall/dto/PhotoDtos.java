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

    /**
     * 一张照片的最小展示信息。
     *
     * <p>冲印风格滤镜（SPEC 2026-12-22）：{@code filterId/filterVersion} 两列都 NULL = 原片。
     * 项目开了 {@code spring.jackson.default-property-inclusion: non_null}，所以原片时这两个字段
     * 在 JSON 里<b>自然省略</b>（不是 null），前端缺省按原片处理。</p>
     *
     * <p>滤镜强度（SPEC 2026-12-22 §0 第 4 条）：{@code filterStrength} 是 0..100 的整数。
     * <b>语义</b>：原片（{@code filterId == null}）→ null（non_null 下省略）；有滤镜但库里
     * {@code filter_strength} 为 NULL（存量行）→ 输出 <b>100</b>（默认满强度）；否则原值。
     * {@code 0} 是合法值（视觉等于原片，但滤镜选择仍然保留），不能当"缺省"处理。</p>
     *
     * <p>作者两列（SPEC 2026-12-23b §0.3）：<b>只有共享相册时间线才有值</b>
     * （{@code ownerId / ownerName}）。个人接口（{@code /api/timeline}、地点、回忆…）
     * 走同一个 {@code toView} 时这两列是 null → 在 {@code non_null} 下<b>自然省略</b>，
     * 所以既有响应一个字段都没多。{@code ownerName} 的规则 = {@code nickname}（空白取
     * {@code username}，再空取 {@code 用户{id}}）。</p>
     */
    public record PhotoView(
            long id,
            String day,        // yyyy-MM-dd
            String city,
            String devModel,
            String thumbUrl,   // /api/photo/{id}/thumb
            String filterId,        // 新增：vintage/cool/silver，NULL=原片 → non_null 下字段省略
            Integer filterVersion,  // 新增：滤镜定义版本，NULL=原片 → 省略
            Integer filterStrength, // 新增：滤镜强度 0..100，NULL=原片 → 省略（存量行读出来按 100）
            Long ownerId,           // 新增：照片作者 user id，仅相册时间线有值 → 其它接口省略
            String ownerName        // 新增：照片作者展示名，仅相册时间线有值 → 其它接口省略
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
            long coverPhotoId,      // 该桶最新一张（shot_day DESC, id DESC 的第一张）
            String coverFilterId,       // 新增：封面那张的滤镜 id，NULL=原片 → 字段省略
            Integer coverFilterVersion, // 新增：封面那张的滤镜版本，NULL=原片 → 字段省略
            Integer coverFilterStrength // 新增：封面那张的滤镜强度 0..100（规则同 PhotoView：NULL=原片省略，存量 NULL→100）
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

    /**
     * {@code POST /api/memory/popup/claim} 的返回：首页「那年今日」弹窗的文案素材（后端算、前端渲染）。
     *
     * <p>口径（SPEC 2026-12-22 §0 第 4 条）：只看「往年同月同日」的最近一年那批 ——
     * {@code yearsAgo = 今天年 - latestYear}、{@code count = 该批张数}、
     * {@code city = 该批非空白城市的众数}（并列取先出现，全空白为 null）。</p>
     *
     * <p>{@code show=false} 时其余字段给 null / 0：项目开了 {@code non_null}，JSON 里自然省略；
     * 前端只在 {@code show=true} 时读这些字段。</p>
     */
    public record RecallPopupResp(boolean show, Integer yearsAgo, String city, int count) {
    }

    /**
     * 回忆预计算的结果（{@code POST /api/admin/job/memory-compute} 与 Job 日志用）。
     *
     * <p>{@code day} = 目标日 yyyy-MM-dd；{@code activeUsers} = 参与计算的活跃用户数
     * （{@code active_flag=1 AND last_open >= day-30}）；{@code written} = 实际写入/更新的行数
     * （没有往年同月同日照片的用户被跳过，不写行）。</p>
     */
    public record MemoryComputeResp(String day, int activeUsers, int written) {
    }

    public record UploadResp(long photoId, String thumbUrl, int thumbSize) {
    }

    /**
     * {@code PUT /api/photo/{id}/filter} 的返回：归一后的滤镜设置。
     * 清成原片时 {@code filterId/filterVersion} 都是 null，在 non_null 下同样省略。
     * {@code filterStrength} 是归一后的强度（0..100，缺省 100）；清成原片时同样是 null（省略）。
     */
    public record PhotoFilterResp(long photoId, String filterId, Integer filterVersion, Integer filterStrength) {
    }
}
