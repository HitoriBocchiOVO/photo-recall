package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.UserDtos;
import com.ysj.photorecall.service.AccountService;
import com.ysj.photorecall.web.dto.BindPhoneReq;
import com.ysj.photorecall.web.dto.ProfileReq;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 用户资料：当前用户信息 / 昵称 / 手机号 / 头像（契约见 SPEC 2026-12-23 §1 第 5–9 条）。
 *
 * <p>所有接口都要令牌（{@code pr_user_id} 由 AuthInterceptor 塞进请求）。
 * 匿名用户也能调 {@code /me} 与 {@code /profile}（返回 {@code registered:false}），
 * 但接口自己再校验 {@code username != null} 的（绑手机号）会回 4001「请先注册账号」。</p>
 */
@RestController
@RequestMapping("/api/user")
@RequiredArgsConstructor
public class UserController {

    private final AccountService accountService;

    /** 当前用户信息（匿名用户：{@code registered:false}，无 username / phone / avatarUrl）。 */
    @GetMapping("/me")
    public ApiResponse<UserDtos.UserView> me(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok(accountService.me(userId));
    }

    /** 改昵称：trim 后 1–20 字，立即生效且不动其它字段。 */
    @PutMapping("/profile")
    public ApiResponse<UserDtos.UserView> updateProfile(@RequestAttribute("pr_user_id") long userId,
                                                        @RequestBody ProfileReq req) {
        return ApiResponse.ok(accountService.updateProfile(userId, req.nickname()));
    }

    /** 绑定手机号（需已注册）：格式 + 唯一校验，成功后可用「手机号 + 密码」登录。 */
    @PostMapping("/bind-phone")
    public ApiResponse<UserDtos.UserView> bindPhone(@RequestAttribute("pr_user_id") long userId,
                                                    @RequestBody BindPhoneReq req) {
        return ApiResponse.ok(accountService.bindPhone(userId, req.phone()));
    }

    /**
     * 上传 / 更换头像（multipart，字段名 {@code file}）。
     *
     * <p>字节数（0 / >1MB）在 service 里校验 —— 0 字节也要给 4001「请选择头像文件」而不是静默成功；
     * 文件字段没带上来（{@code required=false}）按空文件处理，同样走「请选择头像文件」，
     * 不让它变成 5000。</p>
     */
    @PostMapping("/avatar")
    public ApiResponse<UserDtos.AvatarResp> uploadAvatar(@RequestAttribute("pr_user_id") long userId,
                                                         @RequestParam(value = "file", required = false)
                                                         MultipartFile file) throws IOException {
        byte[] bytes = file == null ? null : file.getBytes();
        return ApiResponse.ok(new UserDtos.AvatarResp(accountService.saveAvatar(userId, bytes)));
    }

    /**
     * 取头像字节（仿 {@code TimelineController.thumb}）。
     *
     * <p>{@code <image src>} 发不了请求头，所以允许 {@code ?t=token}（见 AuthInterceptor 的 {@code t} 参数支持）。
     * 无头像 → <b>HTTP 404</b>（不是 4001 信封：图片标签看不出信封，404 才能让前端走占位图）；
     * 有头像 → {@code image/jpeg} + {@code Cache-Control: private, max-age=86400}
     * （版本号在 URL 的 {@code v} 上，换头像即换 URL，缓存自动失效）。</p>
     */
    @GetMapping("/avatar")
    public ResponseEntity<byte[]> avatar(@RequestAttribute("pr_user_id") long userId) {
        byte[] bytes = accountService.avatar(userId);
        if (bytes == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .header("Cache-Control", "private, max-age=86400")
                .body(bytes);
    }
}
