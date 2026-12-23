package com.ysj.photorecall.web.dto;

/**
 * 用邀请码加入家庭的入参：{@code {"code": "AB3D7K9M"}}。
 *
 * <p>校验（空 / 无效 / 大小写）全在 service 里：这里不加 bean validation 注解 ——
 * 前端只认信封里的 {@code code}，{@code @NotBlank} 之类的校验失败会被 Spring 拦成 400，
 * 口径就与「4001 + 契约文案」不一致了。这里统一按「空 → 邀请码无效」处理。</p>
 */
public record FamilyJoinReq(String code) {
}
