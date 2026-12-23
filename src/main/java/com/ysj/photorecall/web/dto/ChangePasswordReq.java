package com.ysj.photorecall.web.dto;

/**
 * 修改密码入参（契约 SPEC 2026-12-23 §1.4）。需要令牌且需已注册账号。
 *
 * @param oldPassword 原密码（明文，只用于 BCrypt matches）
 * @param newPassword 新密码（明文，8–32 位且同时含字母和数字）
 */
public record ChangePasswordReq(String oldPassword, String newPassword) {
}
