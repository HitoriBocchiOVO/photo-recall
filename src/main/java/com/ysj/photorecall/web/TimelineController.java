package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.service.PhotoService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 时间线与缩略图（契约见 03-API §3）。
 *
 * <p>分页只用游标（服务端返回 nextCursor，前端原样回传），不提供 offset
 * —— 时间线会不断插入新照片，offset 必然导致重复与漏项。</p>
 */
@RestController
@RequiredArgsConstructor
public class TimelineController {

    private final PhotoService photoService;

    @GetMapping("/api/timeline")
    public ApiResponse<PhotoDtos.TimelinePage> timeline(@RequestAttribute("pr_user_id") long userId,
                                                        @RequestParam(required = false) String cursor,
                                                        @RequestParam(defaultValue = "30") int size) {
        return ApiResponse.ok(photoService.timeline(userId, cursor, size));
    }

    @GetMapping("/api/timeline/years")
    public ApiResponse<PhotoDtos.YearsResp> years(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok(photoService.years(userId));
    }

    /**
     * 缩略图：直接回字节。
     *
     * <p>{@code <image src>} 发不了自定义请求头，所以这个接口允许 {@code ?t=token} 传令牌
     * （见 AuthInterceptor），鉴权没有因此被放开。</p>
     */
    @GetMapping("/api/photo/{id}/thumb")
    public ResponseEntity<byte[]> thumb(@RequestAttribute("pr_user_id") long userId,
                                        @PathVariable long id) {
        byte[] bytes = photoService.thumb(userId, id);
        if (bytes == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .header("Cache-Control", "private, max-age=86400")
                .body(bytes);
    }

    /**
     * 删除一张照片（软删 + 清 pHash 桶 + 计数减 1 + 删存储文件）。
     *
     * <p>幂等性：重复删同一张返回 4001「照片不存在或已删除」，不做假成功
     * —— 前端据此刷新列表即可，不会出现"提示删了但还在"。</p>
     */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/photo/{id}")
    public ApiResponse<Void> delete(@RequestAttribute("pr_user_id") long userId,
                                    @PathVariable long id) {
        photoService.delete(userId, id);
        return ApiResponse.ok();
    }
}
