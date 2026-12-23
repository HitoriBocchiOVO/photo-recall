package com.ysj.photorecall.web.dto;

/**
 * OWNER 移除成员的入参：{@code {"userId": 7}}。
 *
 * <p>{@code userId} 用包装类型（可 null）：body 缺失 / 字段缺失时按「该成员不在你的家庭里」处理，
 * 由 service 统一抛 4001，不落到 5000。</p>
 */
public record FamilyRemoveMemberReq(Long userId) {
}
