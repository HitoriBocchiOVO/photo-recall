package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.FamilyDtos;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.service.FamilyService;
import com.ysj.photorecall.web.dto.AlbumAddPhotosReq;
import com.ysj.photorecall.web.dto.AlbumCreateReq;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 家庭共享相册（契约见 SPEC 2026-12-23b §一.7–12）。
 *
 * <p>原来的三个占位接口（{@code POST /api/album/{albumId}/invite}、{@code POST /api/album/join}、
 * {@code GET /api/album/{albumId}/timeline}）已<b>全部按新契约重写</b>：前两个路径不再存在
 * （邀请码加入走 {@code POST /api/family/join}），时间线改成下面的口径。</p>
 *
 * <p>越权口径：非成员 / 相册不存在 / 相册属于别的家庭 —— 一律 4001「相册不存在或无权访问」
 * （不泄露存在性）。{@code /api/photo/{id}/thumb} 的越权是 HTTP 404（见 TimelineController）。</p>
 *
 * <p>鉴权照旧由 AuthInterceptor 拦 {@code /api/**}，这里只取 {@code pr_user_id}。</p>
 */
@RestController
@RequiredArgsConstructor
public class AlbumController {

    private final FamilyService familyService;

    /** 我所在家庭的共享相册列表（{@code id DESC}，新建在前）；未加入家庭 → 4001「你还没有加入家庭」。 */
    @GetMapping("/api/album/list")
    public ApiResponse<FamilyDtos.AlbumListResp> list(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok(familyService.listAlbums(userId));
    }

    /**
     * 新建共享相册：{@code {"name": "2024 春节"}}（trim 后 1–20 字，同家庭内不可重名）。
     *
     * @return {@code AlbumSummary}（新建的相册必然是 photoCount=0、没有 cover 字段）
     */
    @PostMapping("/api/album")
    public ApiResponse<FamilyDtos.AlbumSummary> create(@RequestAttribute("pr_user_id") long userId,
                                                      @RequestBody(required = false) AlbumCreateReq req) {
        return ApiResponse.ok(familyService.createAlbum(userId, req == null ? null : req.name()));
    }

    /**
     * 删除共享相册（相册创建者 / 家庭 OWNER）：删相册 + 它的关联，<b>照片不动</b>。data 为空。
     */
    @DeleteMapping("/api/album/{id}")
    public ApiResponse<Void> delete(@RequestAttribute("pr_user_id") long userId,
                                    @PathVariable long id) {
        familyService.deleteAlbum(userId, id);
        return ApiResponse.ok();
    }

    /**
     * 往相册里挑照片：{@code {"photoIds": [11, 12]}}（非空、去重后 ≤200，只能加我自己的）。
     *
     * <p>有一张不合法（不是自己的 / 不存在 / 已删 / 重复残留）→ 整批 4001「只能添加自己的照片」，
     * 不允许部分成功；已在相册里的跳过（幂等）。</p>
     *
     * @return {@code {"added": 2, "skipped": 0}}
     */
    @PostMapping("/api/album/{id}/photos")
    public ApiResponse<FamilyDtos.AddPhotosResp> addPhotos(@RequestAttribute("pr_user_id") long userId,
                                                          @PathVariable long id,
                                                          @RequestBody(required = false) AlbumAddPhotosReq req) {
        return ApiResponse.ok(familyService.addPhotos(userId, id, req == null ? null : req.photoIds()));
    }

    /**
     * 从相册里移除一张照片（<b>只删关联，不删原图</b>）。
     *
     * <p>权限 = 照片所有者本人 / 相册创建者 / 家庭 OWNER；其它成员 → 4001「无权移除这张照片」；
     * 照片不在相册里 → 4001「相册里没有这张照片」。data 为空。</p>
     */
    @DeleteMapping("/api/album/{id}/photos/{photoId}")
    public ApiResponse<Void> removePhoto(@RequestAttribute("pr_user_id") long userId,
                                         @PathVariable long id,
                                         @PathVariable long photoId) {
        familyService.removePhoto(userId, id, photoId);
        return ApiResponse.ok();
    }

    /**
     * 相册时间线：{@code shot_day DESC, id DESC} 游标分页，每项 = PhotoView + ownerId/ownerName。
     *
     * <p>{@code cursor} / {@code size} 的口径与 {@code /api/timeline} 完全一致
     * （size 默认 30、clamp 1..60；非法游标 4001「分页游标非法」）。
     * {@code cursor} 声明成 {@code required = false}：缺参按第一页处理，不让 Spring 抢答 400。</p>
     */
    @GetMapping("/api/album/{id}/timeline")
    public ApiResponse<PhotoDtos.TimelinePage> timeline(@RequestAttribute("pr_user_id") long userId,
                                                        @PathVariable long id,
                                                        @RequestParam(required = false) String cursor,
                                                        @RequestParam(defaultValue = "30") int size) {
        return ApiResponse.ok(familyService.albumTimeline(userId, id, cursor, size));
    }
}
