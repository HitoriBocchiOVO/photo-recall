package com.ysj.photorecall.web.dto;

/**
 * 登录入参（契约 SPEC 2026-12-23 §1.2）。这个接口在 WebConfig 白名单里，不需要令牌。
 *
 * @param account  用户名或绑定的手机号（先按 username 查，未命中再按 phone 查；去首尾空白）
 * @param password 明文密码（只在本次请求内用于 BCrypt matches，不落库、不记日志）
 */
public record LoginReq(String account, String password) {
}
