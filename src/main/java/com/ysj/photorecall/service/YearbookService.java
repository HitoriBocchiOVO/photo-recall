package com.ysj.photorecall.service;

import com.ysj.photorecall.common.BizException;
import com.ysj.photorecall.dao.PhotoDao;
import com.ysj.photorecall.dto.YearbookDtos;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 年度印样册（年度回顾 / Annual Contact Sheet，SPEC 2026-12-25）：纯只读聚合。
 *
 * <p>两个接口共用这一个 service（{@code PhotoService} 已经 900+ 行，不再往里堆）：</p>
 * <ul>
 *   <li>{@link #years}：有照片的年份（倒序，含张数）—— 页头年份 chips 的数据源；</li>
 *   <li>{@link #yearbook}：某一年的整页数据（KPI / 12 个月封面 / 城市 Top3 / 最常用风格）。</li>
 * </ul>
 *
 * <p><b>主集合只有一个</b>：{@code user_id = me AND deleted = 0 AND dup_of IS NULL}
 * （与 timeline / place 同一口径，含匿名用户「设备即用户」）。家庭共享相册里别人的照片、
 * 软删行、被判重复的残留行都不计入任何一个数字。所有查询都在 {@link PhotoDao} 里，本类只做
 * 参数校验与组装，<b>不写库、不开事务、不加缓存</b>（v1 明确不做预热/缓存）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class YearbookService {

    /** {@code firstDay / lastDay} 的输出格式（与 {@code PhotoView.day} 一致）。 */
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** 允许的年份区间（SPEC §一.2）：越界 → 4001「年份超出范围」。 */
    private static final int MIN_YEAR = 1970;
    private static final int MAX_YEAR = 2100;

    /**
     * {@code year} 必须是<b>恰好 4 位数字</b>（{@code 202 / 12345 / abc} 都算格式错）。
     *
     * <p>用正则判而不是 {@code Integer.parseInt}：parseInt 会接受 {@code "+2026"} / {@code "-202"} /
     * {@code " 2026 "}（剥空白后），这些都不该被当成合法年份；而且 {@code "0002026"} 这种也得判成格式错。</p>
     */
    private static final Pattern YEAR_PATTERN = Pattern.compile("\\d{4}");

    /** 12 个月印样格恒定的格数（01–12 都要在，没有照片的月份也占一格）。 */
    private static final int MONTHS_PER_YEAR = 12;

    private final PhotoDao photoDao;

    /**
     * {@code GET /api/yearbook/years}：有照片的年份（倒序，含该年张数）。
     *
     * <p>零照片用户返回 {@code years = []}（{@code code = 0}，不是错误）—— 前端拿到空列表就直接走
     * 空态、不再调 {@code /api/yearbook}（SPEC §0.1-6）。不设条数上限：一个用户最多几十个年份。</p>
     */
    public YearbookDtos.YearbookYearsResp years(long userId) {
        List<PhotoDao.YearCount> raw = photoDao.yearbookYears(userId);
        return new YearbookDtos.YearbookYearsResp(
                raw.stream().map(y -> new YearbookDtos.YearCount(y.year(), y.count())).toList());
    }

    /**
     * {@code GET /api/yearbook?year=}：某一年的年度印样。
     *
     * <p>组装顺序（每一步都只读 {@link PhotoDao}，主集合口径见类注释）：</p>
     * <ol>
     *   <li>解析 {@code year}：空 → 最近有数据的年份（无任何照片 → 当前<b>东八区</b>年，返回空结构）；
     *       非常 4 位数字 → 4001「年份格式应为 yyyy」；不在 1970..2100 → 4001「年份超出范围」；</li>
     *   <li>总览：{@code photoCount / dayCount / cityCount / firstDay / lastDay}；</li>
     *   <li>12 个月：先按月聚合张数，再对有照片的月份各取一条封面（该月 {@code shot_day DESC, id DESC}
     *       第一张）。没有照片的月份补 {@code count = 0 / cover = null}（{@code non_null} 下 cover 省略）；</li>
     *   <li>城市 Top3 与最常用风格：直接按 DAO 的排序取回（排序口径写死在 SQL 里，同数 tie 也确定）。</li>
     * </ol>
     *
     * <p><b>时间范围一律用日期区间</b> {@code [year-01-01, (year+1)-01-01)}，不在 SQL 里用
     * {@code YEAR(shot_day)} 过滤 —— 只有区间谓词才能吃到 {@code idx_pr_photo_alive}。</p>
     *
     * @param yearRaw 原始 {@code year} 查询参数（可 null / 空串 = 缺省）
     */
    public YearbookDtos.YearbookResp yearbook(long userId, String yearRaw) {
        int year = resolveYear(userId, yearRaw);
        LocalDate from = LocalDate.of(year, 1, 1);
        LocalDate to = from.plusYears(1);

        PhotoDao.YearbookSummary summary = photoDao.yearbookSummary(userId, from, to);

        // 月聚合只返回有照片的月份；缺失的月份在下面按 0 补齐，保证 months 恒 12 项、month 1..12 升序
        Map<Integer, Long> monthCounts = new LinkedHashMap<>();
        for (PhotoDao.MonthCount mc : photoDao.monthCounts(userId, from, to)) {
            monthCounts.put(mc.month(), mc.count());
        }

        List<YearbookDtos.MonthCell> months = new ArrayList<>(MONTHS_PER_YEAR);
        for (int month = 1; month <= MONTHS_PER_YEAR; month++) {
            long count = monthCounts.getOrDefault(month, 0L);
            YearbookDtos.MonthCover cover = null;
            if (count > 0) {
                LocalDate monthFrom = LocalDate.of(year, month, 1);
                PhotoDao.PhotoRow row = photoDao.monthCover(userId, monthFrom, monthFrom.plusMonths(1));
                if (row != null) {
                    cover = new YearbookDtos.MonthCover(row.id(), row.filterId(), row.filterVersion(),
                            // 强度口径与 PhotoView 完全一致（原片 → null 省略；存量 NULL → 100）
                            PhotoService.filterStrengthForView(row.filterId(), row.filterStrength()));
                }
            }
            months.add(new YearbookDtos.MonthCell(month, count, cover));
        }

        List<YearbookDtos.CityCount> cities = photoDao.yearbookCities(userId, from, to).stream()
                .map(c -> new YearbookDtos.CityCount(c.label(), c.count()))
                .toList();

        PhotoDao.TopFilterRow top = photoDao.yearbookTopFilter(userId, from, to);
        YearbookDtos.TopFilter topFilter = top == null ? null
                : new YearbookDtos.TopFilter(top.filterId(), top.filterVersion(), top.count());

        log.info("[年度印样] userId={} year={} photos={} days={} cities={} topFilter={}",
                userId, year, summary.photoCount(), summary.dayCount(), summary.cityCount(),
                topFilter == null ? "-" : topFilter.filterId() + "/" + topFilter.filterVersion());

        return new YearbookDtos.YearbookResp(
                year,
                summary.photoCount(),
                summary.dayCount(),
                summary.cityCount(),
                summary.firstDay() == null ? null : summary.firstDay().format(DAY),
                summary.lastDay() == null ? null : summary.lastDay().format(DAY),
                months, cities, topFilter);
    }

    /**
     * 解析 {@code year} 参数（<b>校验顺序与文案按 SPEC §一.2 写死</b>，不新增错误码，全走 4001）：
     * <ol>
     *   <li>null / 空串 / 只含空白 → 缺省：先查有照片的年份列表（DAO 已倒序）取第一条；
     *       列表为空（零照片用户）→ 当前东八区年（{@link RecallPopupService#today()}）——
     *       不是「今年」的默认逻辑，也不依赖 JVM 默认时区；</li>
     *   <li>{@code trim} 后不是 4 位数字 → 4001「年份格式应为 yyyy」；</li>
     *   <li>不在 {@code 1970..2100} → 4001「年份超出范围」。</li>
     * </ol>
     *
     * <p>两步校验的顺序不能反：{@code "abc"} 要报「格式」，{@code "1800"} 要报「范围」，
     * 先判范围会让格式错也报「超出范围」。</p>
     */
    private int resolveYear(long userId, String yearRaw) {
        String raw = yearRaw == null ? "" : yearRaw.trim();
        if (raw.isEmpty()) {
            List<PhotoDao.YearCount> photoYears = photoDao.yearbookYears(userId);
            return photoYears.isEmpty()
                    ? RecallPopupService.today().getYear()
                    : photoYears.get(0).year();
        }
        if (!YEAR_PATTERN.matcher(raw).matches()) {
            throw BizException.param("年份格式应为 yyyy");
        }
        int year = Integer.parseInt(raw);
        if (year < MIN_YEAR || year > MAX_YEAR) {
            throw BizException.param("年份超出范围");
        }
        return year;
    }
}
