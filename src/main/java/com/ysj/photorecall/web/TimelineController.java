package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.service.PhotoService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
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

    /**
     * 改一张照片的冲印风格（非破坏性：只改库里的一条配方，缩略图字节不动）。
     *
     * <p>body：{@code {"filterId":"silver","filterVersion":2,"filterStrength":60}}；
     * 清成原片：{@code {"filterId":""}}（或 {@code filterId} 为 null / 不传）
     * —— 此时 {@code filterVersion / filterStrength} 传什么都会被忽略（不校验，也不落库）。</p>
     *
     * <p>{@code filterVersion / filterStrength} 在 JSON 里可能是数字也可能是数字字符串，两种都收；
     * 其它（{@code "abc"} / {@code 1.5} 等）→ 4001。未知 filterId、version 越界或缺失 → 4001（见 service）。
     * {@code filterStrength} 缺省 / null → 100（默认满强度）；给了就必须是 0..100 的整数，
     * 否则 4001「filterStrength 必须是 0..100 的整数」。
     * 别人的 / 不存在 / 已删的照片 → 与 {@link #delete} 一致：4001「照片不存在」，不新增错误码。</p>
     *
     * <p>幂等：同值重复 PUT 仍返回 {@code code=0}；只改 strength（同 id/version）也会落库。</p>
     */
    @PutMapping("/api/photo/{id}/filter")
    public ApiResponse<PhotoDtos.PhotoFilterResp> setFilter(@RequestAttribute("pr_user_id") long userId,
                                                           @PathVariable long id,
                                                           @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> payload = body == null ? Map.of() : body;
        Object rawId = payload.get("filterId");
        String filterId = rawId == null ? null : String.valueOf(rawId);
        // 清空原片时 version/strength 一律忽略，所以只在 filterId 非空时才解析它们
        // （否则空串里带个乱写的 version/strength 会误报 4001）
        Integer filterVersion = null;
        Integer filterStrength = null;
        if (filterId != null && !filterId.isBlank()) {
            filterVersion = PhotoService.parseFilterVersion(payload.get("filterVersion"));
            filterStrength = PhotoService.parseFilterStrength(payload.get("filterStrength"));
        }
        return ApiResponse.ok(photoService.setFilter(userId, id, filterId, filterVersion, filterStrength));
    }
}
