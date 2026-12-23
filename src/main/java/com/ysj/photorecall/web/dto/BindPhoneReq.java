package com.ysj.photorecall.web.dto;

/**
 * 绑定手机号入参（契约 SPEC 2026-12-23 §1.7）：{@code POST /api/user/bind-phone {phone}}。
 *
 * <p>本期没有短信验证码：号码只做格式 + 唯一性校验，绑上就算绑上（{@code phone_verified} 恒 0）。</p>
 */
public record BindPhoneReq(String phone) {
}
