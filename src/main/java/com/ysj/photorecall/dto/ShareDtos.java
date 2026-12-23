package com.ysj.photorecall.dto;

import java.util.List;

/**
 * 分享 / 公开只读链接的返回体（SPEC 2026-12-23 §0.3，字段名一字不改）。
 *
 * <p>项目开了 {@code spring.jackson.default-property-inclusion: non_null}，所以每处标
 * 「可空」的字段在值为 null 时<b>在 JSON 里自然省略</b>，不是 null。</p>
 */
public final class ShareDtos {

    private ShareDtos() {
    }

    /**
     * {@code POST /api/share} 的返回：{@code {key, expiresAt, caption?}}。
     *
     * <p>{@code key} = 16 位 base62；{@code expiresAt} = {@code yyyy-MM-dd HH:mm:ss}（本地时区）；
     * {@code caption} 为 null（没传 / 全是空白）时字段省略 —— 复用有效分享时回显的是<b>刚更新的</b>
     * caption，新建时就是本次传入的那个。</p>
     */
    public record ShareCreateResp(String key, String expiresAt, String caption) {
    }

    /**
     * 「我的分享」的一条。
     *
     * <p>{@code day} = 照片 {@code shot_day}（{@code yyyy-MM-dd}）；
     * {@code thumbUrl} = {@code /api/photo/{photoId}/thumb}（作者用自己的令牌取，不是公开图地址）；
     * {@code active} = {@code revoked == 0 && expire_at > now}（恒输出，列表不过滤失效行，
     * 靠它标「已失效」）；{@code viewCount} = 只读页打开次数。</p>
     *
     * <p><b>滤镜三字段（2026-12-23c 补丁）</b>：口径与 {@code PhotoView} 一样 ——
     * {@code filterId == null}（原片）→ 三个都是 null（{@code non_null} 下三段全省略）；
     * 有滤镜但库里 {@code filter_strength} 为 NULL（存量行）→ {@code filterStrength} 输出 100。
     * 目的是让「我的分享」列表的缩略图也能套上当前风格。</p>
     */
    public record ShareItem(
            String key,
            long photoId,
            String day,             // yyyy-MM-dd
            String city,            // 可空 → 字段省略
            String caption,         // 可空 → 字段省略
            String filterId,        // 原片 → 字段省略
            Integer filterVersion,  // 原片 → 字段省略
            Integer filterStrength, // 原片 → 字段省略（存量 NULL → 100）
            String thumbUrl,        // /api/photo/{photoId}/thumb
            String createdAt,    // yyyy-MM-dd HH:mm:ss
            String expiresAt,    // yyyy-MM-dd HH:mm:ss
            boolean active,
            int viewCount
    ) {
    }

    /** 「我的分享」：{@code items} 按 {@code id DESC}，最多 100 条（不过滤 revoked / 过期）。 */
    public record ShareMineResp(List<ShareItem> items) {
    }

    /**
     * {@code GET /api/pub/share/{key}} 的返回（公开只读页的全部数据）。
     *
     * <p>只给卡片需要的东西：日期 / 城市 / 文案 / 冲印风格三件套 / 公开缩略图地址 ——
     * <b>不含用户名、userId、手机号或任何其它数据</b>（SPEC §0.1-3）。</p>
     *
     * <p>滤镜三字段口径与 {@code PhotoView} / {@code PlaceSummary} 完全一致：
     * {@code filterId == null}（原片）→ 三个都是 null（{@code non_null} 下三段全省略）；
     * 有滤镜但库里 {@code filter_strength} 为 NULL（存量行）→ {@code filterStrength} 输出 100。</p>
     *
     * <p>{@code thumbUrl} = {@code /api/pub/share/{key}/thumb}（公开地址，<b>不带 token</b>）。</p>
     */
    public record PublicShareResp(
            String day,             // yyyy-MM-dd
            String city,            // 可空 → 字段省略
            String caption,         // 可空 → 字段省略
            String filterId,        // 原片 → 字段省略
            Integer filterVersion,  // 原片 → 字段省略
            Integer filterStrength, // 原片 → 字段省略（存量 NULL → 100）
            String thumbUrl         // /api/pub/share/{key}/thumb
    ) {
    }
}
