package com.ysj.photorecall.web.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;

/**
 * 创建 / 复用分享的入参：{@code {"photoId": 88, "caption": "春节 · 广州"}}。
 *
 * <p>两个字段都可省略：{@code photoId} 缺失 → service 回 4001「照片不存在」；
 * {@code caption} 缺失 / null / 空串 → 视为「没有文案」（{@code trim} 后空串同样是 null）。</p>
 *
 * <p><b>为什么 photoId 走一个宽松工厂</b>：SPEC §一.1 要求 {@code photoId} 缺失 / <b>非数字</b>
 * 一律回 4001「照片不存在」，而不是「请求体格式不正确」或 5000。如果字段直接声明成 {@code Long}，
 * 客户端传 {@code "photoId": "abc"} 会在 Jackson 反序列化阶段就炸成
 * {@code HttpMessageNotReadableException}（全局兜底回的是另一句话）。所以这里用一个
 * {@code @JsonCreator} 静态工厂把 JSON 的原始值接住：能解析成整数的（数字或数字字符串）→ {@code Long}，
 * 其它（缺失 / null / 空串 / 非数字 / 小数）→ {@code null}，交给 service 统一给「照片不存在」。</p>
 *
 * <p>record 的形状（{@code ShareCreateReq(Long photoId, String caption)}）与 SPEC §二.5 一致。</p>
 */
public record ShareCreateReq(Long photoId, String caption) {

    /**
     * 宽松反序列化工厂（唯一的 creator）：把 JSON 原始值归一成 {@code (Long, String)}。
     *
     * <p>{@code caption} 也接原始值：给了字符串就是它本身；给了非字符串（数字等）用
     * {@code String.valueOf} 兜一下，不给 / null 就是 null —— 文案的 trim / 码点数校验在 service 里做。</p>
     */
    @JsonCreator
    public static ShareCreateReq of(@JsonProperty("photoId") Object rawPhotoId,
                                    @JsonProperty("caption") Object rawCaption) {
        return new ShareCreateReq(toLongOrNull(rawPhotoId),
                rawCaption == null ? null : String.valueOf(rawCaption));
    }

    /**
     * 把 JSON 原始值解析成照片 id；<b>解析不出来一律给 null</b>（由 service 回「照片不存在」）。
     *
     * <ul>
     *   <li>数字（{@code 88}）→ 原值；小数（{@code 88.5}）或非整数值 → null；</li>
     *   <li>字符串（{@code "88"}）→ {@code 88}；{@code "abc"} / 空串 → null；</li>
     *   <li>null / 数组 / 对象 / 布尔 → null。</li>
     * </ul>
     */
    private static Long toLongOrNull(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof Number) {
            try {
                return new BigDecimal(raw.toString()).longValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                return null;
            }
        }
        if (raw instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            try {
                return Long.parseLong(trimmed);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }
}
