package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.service.PhotoService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 按地点回顾（契约见 SPEC 2026-12-17 §一）。
 *
 * <p>两个都是只读接口：{@code /api/place/list} 给「去过的地方」列表，
 * {@code /api/place/photos} 给某个地点的照片（游标分页）。</p>
 *
 * <p>鉴权没有特殊处理：{@code /api/**} 已被 AuthInterceptor 统一拦（见 WebConfig），
 * 这里只取 {@code pr_user_id}，用户隔离靠它。</p>
 */
@RestController
@RequiredArgsConstructor
public class PlaceController {

    private final PhotoService photoService;

    /** 地点列表（含「未知地点」桶，固定排最后）。 */
    @GetMapping("/api/place/list")
    public ApiResponse<PhotoDtos.PlaceListResp> placeList(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok(photoService.placeList(userId));
    }

    /**
     * 某地点的照片（游标分页）。
     *
     * <p>注意 {@code key} 声明成 {@code required = false}：缺参要让 service 抛
     * {@code BizException.param}（4001）而不是 Spring 的 400 —— 前端只认信封里的 code。</p>
     */
    @GetMapping("/api/place/photos")
    public ApiResponse<PhotoDtos.TimelinePage> placePhotos(@RequestAttribute("pr_user_id") long userId,
                                                         @RequestParam(required = false) String key,
                                                         @RequestParam(required = false) String cursor,
                                                         @RequestParam(defaultValue = "30") int size) {
        return ApiResponse.ok(photoService.placePhotos(userId, key, cursor, size));
    }
}
