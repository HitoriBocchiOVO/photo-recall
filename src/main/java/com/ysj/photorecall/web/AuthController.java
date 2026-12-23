package com.ysj.photorecall.web;

import com.ysj.photorecall.auth.TokenService;
import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.UserDtos;
import com.ysj.photorecall.service.AccountService;
import com.ysj.photorecall.web.dto.AuthRegisterReq;
import com.ysj.photorecall.web.dto.ChangePasswordReq;
import com.ysj.photorecall.web.dto.LoginReq;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 账号认证：注册 / 登录 / 登出 / 改密码（契约见 SPEC 2026-12-23 §1 第 1–4 条）。
 *
 * <p>除 {@code /api/auth/login} 在 {@code WebConfig} 白名单里之外，其余都要令牌
 * （{@code AuthInterceptor} 会往请求里塞 {@code pr_user_id} 与 {@code pr_token}）。</p>
 *
 * <p>这里只做参数搬运：所有校验与文案都在 {@code AccountService} 里，
 * 失败一律 4001 + 契约写死的文案。</p>
 */
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AccountService accountService;

    /**
     * 注册：把<b>当前匿名会话</b>就地升级成账号（同一个 userId，照片零迁移）。
     *
     * @return {@code {userId, token, user}} —— token 是新令牌（指向同一个 userId）
     */
    @PostMapping("/register")
    public ApiResponse<UserDtos.AuthResp> register(@RequestAttribute("pr_user_id") long userId,
                                                   @RequestBody AuthRegisterReq req) {
        return ApiResponse.ok(accountService.register(userId, req.username(), req.password(), req.nickname()));
    }

    /**
     * 登录（白名单，不需要令牌）：用户名或手机号 + 密码。
     *
     * @return {@code {userId, token, user}} —— token 指向<b>账号</b>的 userId
     */
    @PostMapping("/login")
    public ApiResponse<UserDtos.AuthResp> login(@RequestBody LoginReq req) {
        return ApiResponse.ok(accountService.login(req.account(), req.password()));
    }

    /**
     * 登出：吊销当前令牌（Redis，TTL 到 exp）+ 账号用户解绑设备。
     *
     * <p>请求体为空/不带都可以。前端收到成功后清本地 token 并调 {@code device/register}
     * 建新的匿名会话。</p>
     */
    @PostMapping("/logout")
    public ApiResponse<Void> logout(@RequestAttribute("pr_user_id") long userId,
                                    @RequestAttribute("pr_token") TokenService.TokenInfo token) {
        accountService.logout(userId, token);
        return ApiResponse.ok();
    }

    /**
     * 修改密码：校验原密码 → 换 hash 且 token_epoch + 1（此前所有令牌失效）→ 回新令牌。
     *
     * @return {@code {token}} —— 前端拿它替换本地 token
     */
    @PostMapping("/password")
    public ApiResponse<UserDtos.PasswordResp> changePassword(@RequestAttribute("pr_user_id") long userId,
                                                             @RequestBody ChangePasswordReq req) {
        return ApiResponse.ok(accountService.changePassword(userId, req.oldPassword(), req.newPassword()));
    }
}
