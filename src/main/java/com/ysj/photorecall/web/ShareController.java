package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.ShareDtos;
import com.ysj.photorecall.service.ShareService;
import com.ysj.photorecall.web.dto.ShareCreateReq;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 分享管理（<b>要令牌</b>）：创建 / 复用、我的分享、撤销（SPEC 2026-12-23 §一.1–3）。
 *
 * <p>鉴权没有特殊处理：{@code /api/**} 已被 {@code AuthInterceptor} 统一拦（见 WebConfig），
 * 这里只取 {@code pr_user_id}。<b>白名单只放行 {@code /api/pub/share/**}</b>，
 * 本类的 {@code /api/share/**} 三个接口都必须带令牌（SPEC §0.1-15）。</p>
 *
 * <p>公开只读的两个接口在 {@link PublicShareController}（另一个 controller、另一个前缀），
 * 别把它们混到这里 —— 混进来就得在路径上开口子。</p>
 *
 * <p>所有校验与文案都在 {@link ShareService} 里（4001 + 契约写死的中文，不新增错误码），
 * Controller 只做参数搬运。写接口的 body 声明成 {@code required = false}：body 缺失要让 service
 * 给出契约里的文案（缺 photoId → 「照片不存在」），而不是 Spring 的 400。</p>
 */
@RestController
@RequestMapping("/api/share")
@RequiredArgsConstructor
public class ShareController {

    private final ShareService shareService;

    /**
     * 给一张自己的照片建（或复用）一条有效分享。
     *
     * <p>body：{@code {"photoId": 88, "caption": "春节 · 广州"}}（caption 可省略 / null / 空串）。
     * 同一张照片已有有效分享 → 返回<b>同一个 key</b>、{@code expiresAt} 不变、只更新 caption；
     * 否则新建（{@code expiresAt = now + 7 天}）。</p>
     *
     * <p>别人的 / 不存在的 / 已删 / 已判重复的照片、{@code photoId} 缺失或非数字 → 4001「照片不存在」；
     * caption 按码点 > 20 → 4001「文案最多 20 个字」。</p>
     */
    @PostMapping
    public ApiResponse<ShareDtos.ShareCreateResp> create(@RequestAttribute("pr_user_id") long userId,
                                                         @RequestBody(required = false) ShareCreateReq req) {
        return ApiResponse.ok(shareService.create(userId,
                req == null ? null : req.photoId(),
                req == null ? null : req.caption()));
    }

    /**
     * 我的分享：{@code items} 按 {@code id DESC}，最多 100 条，<b>不过滤 revoked / 过期</b>
     * （靠每条的 {@code active} 标明是否还有效）。
     *
     * <p>每条的字段见 {@code ShareDtos.ShareItem}：{@code key / photoId / day / city? / caption? /
     * filterId? / filterVersion? / filterStrength? / thumbUrl / createdAt / expiresAt / active /
     * viewCount}。滤镜三字段（2026-12-23c 补丁）与 {@code PhotoView} 同口径：原片时全省略，
     * {@code filterStrength} 存量 NULL → 100。</p>
     */
    @GetMapping("/mine")
    public ApiResponse<ShareDtos.ShareMineResp> mine(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok(shareService.mine(userId));
    }

    /**
     * 撤销我的一条分享（{@code revoked = 1}，不物理删）。
     *
     * <p>不存在 / 不是我的 → 4001「分享不存在」（同一句话，不泄露 key 是否存在）；
     * 重复撤销幂等成功。</p>
     */
    @DeleteMapping("/{key}")
    public ApiResponse<Void> revoke(@RequestAttribute("pr_user_id") long userId,
                                    @PathVariable String key) {
        shareService.revoke(userId, key);
        return ApiResponse.ok();
    }
}
