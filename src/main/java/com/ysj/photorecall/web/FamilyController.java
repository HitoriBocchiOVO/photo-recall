package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.FamilyDtos;
import com.ysj.photorecall.service.FamilyService;
import com.ysj.photorecall.web.dto.FamilyJoinReq;
import com.ysj.photorecall.web.dto.FamilyRemoveMemberReq;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 家庭组：家庭信息 / 创建 / 邀请码加入 / 退出（OWNER = 解散）/ 轮换邀请码 / 移除成员
 * （契约见 SPEC 2026-12-23b §一.1–6）。
 *
 * <p>鉴权没有特殊处理：{@code /api/**} 已被 {@code AuthInterceptor} 统一拦（见 WebConfig），
 * 这里只取 {@code pr_user_id}。所有校验与文案都在 {@link FamilyService} 里
 * （4001 + 契约写死的中文，不新增错误码），Controller 只做参数搬运。</p>
 *
 * <p>写接口的 body 都声明成 {@code required = false}：body 缺失要让 service 给出
 * 契约里的文案（例如 join 缺 code → 「邀请码无效」），而不是 Spring 的 400。</p>
 */
@RestController
@RequestMapping("/api/family")
@RequiredArgsConstructor
public class FamilyController {

    private final FamilyService familyService;

    /** 当前用户的家庭信息；未加入 → {@code {"inFamily": false}}。 */
    @GetMapping("/me")
    public ApiResponse<FamilyDtos.FamilyInfo> me(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok(familyService.me(userId));
    }

    /**
     * 创建家庭（无 body）：我成为 OWNER，返回 {@code FamilyInfo}（role=OWNER、邀请码、成员只有自己）。
     *
     * <p>匿名用户（未注册账号）→ 4001「请先注册账号」；已属于任何家庭 → 4001「你已经在一个家庭里了」。</p>
     */
    @PostMapping("/create")
    public ApiResponse<FamilyDtos.FamilyInfo> create(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok(familyService.create(userId));
    }

    /**
     * 用邀请码加入家庭（成为 VIEWER）：{@code {"code": "AB3D7K9M"}}（小写也行，服务端 trim + 转大写）。
     *
     * <p>已在这个家庭 → 幂等成功；已在别的家庭 → 4001「你已经在另一个家庭里了」；
     * 码无效 → 4001「邀请码无效」；人数满 20 → 4001「家庭人数已达上限」。</p>
     */
    @PostMapping("/join")
    public ApiResponse<FamilyDtos.FamilyInfo> join(@RequestAttribute("pr_user_id") long userId,
                                                   @RequestBody(required = false) FamilyJoinReq req) {
        return ApiResponse.ok(familyService.join(userId, req == null ? null : req.code()));
    }

    /**
     * 退出家庭（VIEWER）/ 解散家庭（OWNER，删家庭 + 成员 + 相册 + 关联，照片行不动）。
     *
     * @return 恒为 {@code {"inFamily": false}}
     */
    @PostMapping("/leave")
    public ApiResponse<FamilyDtos.FamilyInfo> leave(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok(familyService.leave(userId));
    }

    /**
     * 轮换邀请码（仅 OWNER）：新码与旧码不同，旧码立即失效。
     *
     * @return {@code {"inviteCode": "新码"}}
     */
    @PostMapping("/invite/rotate")
    public ApiResponse<FamilyDtos.InviteResp> rotateInvite(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok(familyService.rotateInvite(userId));
    }

    /**
     * OWNER 移除某个成员：{@code {"userId": 7}}。成功时 data 为空（{@code ApiResponse.ok()}）。
     *
     * <p>非 OWNER → 4001「只有家庭创建者可以这么做」；移自己 → 4001「不能移除自己」；
     * 目标不是本家庭成员 → 4001「该成员不在你的家庭里」。</p>
     */
    @PostMapping("/member/remove")
    public ApiResponse<Void> removeMember(@RequestAttribute("pr_user_id") long userId,
                                          @RequestBody(required = false) FamilyRemoveMemberReq req) {
        familyService.removeMember(userId, req == null ? null : req.userId());
        return ApiResponse.ok();
    }
}
