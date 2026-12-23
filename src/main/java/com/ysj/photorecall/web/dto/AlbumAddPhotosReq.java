package com.ysj.photorecall.web.dto;

import java.util.List;

/**
 * 往共享相册里挑照片的入参：{@code {"photoIds": [11, 12]}}。
 *
 * <p>「空 → 请选择照片」「去重后 >200 → 一次最多 200 张」「每张都必须是我自己的 → 否则整批不落」
 * 三条校验都在 service 里（4001 + 契约文案）；这里不做 bean validation
 * （否则 {@code @Size(max=200)} 失败会变成 Spring 400，而不是信封里的 4001）。</p>
 */
public record AlbumAddPhotosReq(List<Long> photoIds) {
}
