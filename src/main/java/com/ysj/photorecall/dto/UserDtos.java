package com.ysj.photorecall.dto;

/**
 * 用户账号体系的返回体（契约见 SPEC 2026-12-23 §1）。
 *
 * <p>项目开了 {@code spring.jackson.default-property-inclusion: non_null}，
 * 所以下面所有 {@code null} 字段在 JSON 里<b>自然省略</b>（不是输出 null）——
 * 匿名用户的 {@code username/phone/phoneVerified/avatarUrl} 因此直接消失，前端按"缺省"判断。</p>
 */
public final class UserDtos {

    private UserDtos() {
    }

    /**
     * 当前用户视图（{@code /api/user/me}、登录 / 注册 / 绑手机 / 改资料的 {@code user} 字段共用）。
     *
     * @param id            用户 id
     * @param registered    是否已注册账号（{@code username != null}）；匿名用户 false
     * @param username      用户名；匿名时省略
     * @param nickname      昵称；未设置省略
     * @param phone         完整手机号（只回给本人）；未绑定省略
     * @param phoneVerified 是否已验证；<b>未绑定手机时省略</b>（不是 false）；本期恒 false
     * @param avatarUrl     形如 {@code /api/user/avatar?v={md5前8位}}；无头像省略。
     *                      前端自己拼 {@code BASE_URL + avatarUrl + '&t=' + token}
     */
    public record UserView(
            long id,
            boolean registered,
            String username,
            String nickname,
            String phone,
            Boolean phoneVerified,
            String avatarUrl) {
    }

    /**
     * 注册 / 登录的返回：新令牌 + 当前用户视图。
     *
     * <p>{@code userId} 与 {@code user.id} 是同一个人 —— 都回是因为前端两处会分别用到
     * （存 token 时用 {@code token}，展示时用 {@code user}）。</p>
     */
    public record AuthResp(long userId, String token, UserView user) {
    }

    /** 改密码的返回：只有新令牌（旧令牌含当前已全部失效）。 */
    public record PasswordResp(String token) {
    }

    /** 上传头像的返回：{@code {avatarUrl:"/api/user/avatar?v=xxxxxxxx"}}（版本号 = md5 前 8 位）。 */
    public record AvatarResp(String avatarUrl) {
    }
}
