package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.YearbookDtos;
import com.ysj.photorecall.service.YearbookService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 年度印样册（年度回顾 / Annual Contact Sheet，契约见 SPEC 2026-12-25 §一）。
 *
 * <p>两个都是<b>只读</b>接口，都<b>要令牌</b>：{@code /api/yearbook/**} 照常被
 * {@code AuthInterceptor} 统一拦（见 WebConfig），<b>没有加任何白名单</b>；用户隔离只靠
 * {@code pr_user_id}，不读任何来自请求体的 userId。匿名用户（设备即用户）本来就是正常登录用户，
 * 同样带令牌访问。</p>
 *
 * <p>所有校验与文案都在 {@link YearbookService} 里（4001 + 契约写死的中文，不新增错误码），
 * Controller 只做参数搬运。{@code year} 声明成 {@code required = false}：缺参要走 service 的
 * 「缺省 = 最近有数据的年份」，而不是 Spring 的 400（前端只认信封里的 code）。</p>
 */
@RestController
@RequiredArgsConstructor
public class YearbookController {

    private final YearbookService yearbookService;

    /**
     * 有照片的年份列表（倒序，含该年张数）。
     *
     * <p>{@code data} = {@code {years:[{year:2026, count:86}, ...]}}；零照片用户 → {@code {years:[]}}（code=0）。</p>
     */
    @GetMapping("/api/yearbook/years")
    public ApiResponse<YearbookDtos.YearbookYearsResp> years(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok(yearbookService.years(userId));
    }

    /**
     * 某一年的年度印样：KPI（张数 / 天数 / 地方数）+ 12 个月封面 + 城市 Top3 + 最常用风格。
     *
     * <p>{@code year} 缺省（不传 / 空串）→ 最近有数据的年份（无任何照片 → 当前东八区年 + 空结构）；
     * 非 4 位数字 → 4001「年份格式应为 yyyy」；不在 1970..2100 → 4001「年份超出范围」。</p>
     */
    @GetMapping("/api/yearbook")
    public ApiResponse<YearbookDtos.YearbookResp> yearbook(@RequestAttribute("pr_user_id") long userId,
                                                          @RequestParam(required = false) String year) {
        return ApiResponse.ok(yearbookService.yearbook(userId, year));
    }
}
