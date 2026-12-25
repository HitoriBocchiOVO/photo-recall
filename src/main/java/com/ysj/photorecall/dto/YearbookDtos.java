package com.ysj.photorecall.dto;

import java.util.List;

/**
 * 年度印样册的返回体（SPEC 2026-12-25 §0.2，字段名一字不改）。
 *
 * <p>项目开了 {@code spring.jackson.default-property-inclusion: non_null}，所以标「可空」的字段
 * 在值为 null 时<b>在 JSON 里自然省略</b>，不是 null：
 * {@code cover / firstDay / lastDay / topFilter} 缺数据时省略；
 * {@code months} 恒 12 项、{@code cities} 恒输出（无城市时是 {@code []}）。</p>
 *
 * <p>封面滤镜三字段与 {@code PhotoView} 同一套口径：{@code filterId == null}（原片）→ 三个都是 null
 * （{@code non_null} 下三段全省略）；有滤镜但库里 {@code filter_strength} 为 NULL（存量行）→
 * {@code filterStrength} 输出 100（落在 service 里，规则见 {@code PhotoService#filterStrengthForView}）。</p>
 */
public final class YearbookDtos {

    private YearbookDtos() {
    }

    /** 一个「有照片的年份」+ 该年张数（{@code GET /api/yearbook/years}）。 */
    public record YearCount(int year, long count) {
    }

    /** 有照片的年份列表：倒序、只含 {@code count > 0}；零照片用户 → {@code years = []}（code=0）。 */
    public record YearbookYearsResp(List<YearCount> years) {
    }

    /**
     * 某个月印样格的封面：该月最新一张（{@code shot_day DESC, id DESC} 第一条）。
     *
     * <p>{@code filterId / filterVersion / filterStrength}：原片时三个都省略；非原片时
     * {@code filterStrength} 恒输出（库里 NULL → 100）。</p>
     */
    public record MonthCover(long photoId, String filterId, Integer filterVersion, Integer filterStrength) {
    }

    /**
     * 12 个月印样格的一格。
     *
     * <p>{@code months} 恒 12 项（{@code month} 1..12 升序）；{@code count = 0} 的月份
     * {@code cover} 为 null → 字段省略（前端画虚线占位，不隐藏这一格）。</p>
     */
    public record MonthCell(int month, long count, MonthCover cover) {
    }

    /** 该年城市 Top3 的一条：{@code label = TRIM(city)} 原文（不拆省/市），空 / 纯空格 city 不统计不出现。 */
    public record CityCount(String label, long count) {
    }

    /** 该年非原片里出现次数最多的一组 {@code (filterId, filterVersion)}；该年全是原片（或无照片）→ 省略。 */
    public record TopFilter(String filterId, int filterVersion, long count) {
    }

    /**
     * {@code GET /api/yearbook?year=} 的返回：年度印样的一整页数据。
     *
     * <p>{@code year} = 最终使用的年份（参数缺省时是「最近有数据的年份」）；
     * {@code photoCount / dayCount / cityCount} = 张数 / 天数 / 非空城市去重数；
     * {@code firstDay / lastDay} = 该年最早 / 最晚 {@code shot_day}（{@code yyyy-MM-dd}），
     * 该年零照片时为 null → 字段省略。</p>
     */
    public record YearbookResp(
            int year,
            long photoCount,
            long dayCount,
            long cityCount,
            String firstDay,            // yyyy-MM-dd，零照片 → 省略
            String lastDay,             // yyyy-MM-dd，零照片 → 省略
            List<MonthCell> months,     // 恒 12 项，month 1..12 升序
            List<CityCount> cities,     // Top3；无城市 → []
            TopFilter topFilter         // 全是原片 / 无照片 → 省略
    ) {
    }
}
