package com.ysj.photorecall.web.dto;

/**
 * 完善资料入参（契约 SPEC 2026-12-23 §1.6）：{@code PUT /api/user/profile {nickname}}。
 *
 * <p>只有昵称一个字段：改昵称<i>立即生效且不影响其它列</i>（SQL 里就只 SET nickname）。</p>
 */
public record ProfileReq(String nickname) {
}
