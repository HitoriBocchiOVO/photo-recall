package com.ysj.photorecall.web.dto;

/**
 * 注册入参（契约 SPEC 2026-12-23 §1.1）。
 *
 * <p>不加 jakarta 校验注解：用户名/密码的失败文案是写死在接口契约里的
 * （「用户名需为 3–20 位字母、数字或下划线」等），统一由 {@code AccountService} 校验并抛
 * {@code BizException.param(文案)}，避免 @Valid 的 {@code 字段: 消息} 格式漏到前端。</p>
 *
 * @param username 用户名 3–20 位字母/数字/下划线（必填）
 * @param password 密码 8–32 位且同时含字母和数字（必填）
 * @param nickname 昵称 1–20 字（选填；空/不传 = 不动原值）
 */
public record AuthRegisterReq(String username, String password, String nickname) {
}
