package com.ysj.photorecall.web.dto;

/**
 * 新建共享相册的入参：{@code {"name": "2024 春节"}}。
 *
 * <p>name 的 trim / 空 / 20 字上限 / 同家庭重名校验全在 service 里（4001 + 契约文案），
 * 这里不做 bean validation，避免出现 Spring 400 与 4001 两套失败形态。</p>
 */
public record AlbumCreateReq(String name) {
}
