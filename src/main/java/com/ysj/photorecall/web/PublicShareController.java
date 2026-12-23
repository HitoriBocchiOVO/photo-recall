package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.ShareDtos;
import com.ysj.photorecall.service.ShareService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 公开只读链接（<b>无令牌</b>）：meta + 缩略图（SPEC 2026-12-23 §一.4–5）。
 *
 * <p><b>为什么单独一个 controller、单独的前缀 {@code /api/pub/share}</b>：白名单
 * （{@code WebConfig.excludePathPatterns}）只放这一条 {@code "/api/pub/share/**"}，
 * 需要令牌的 {@code /api/share/**}（mine / create / revoke）一点都没被放开。
 * 把公开接口混进 {@code ShareController} 就得在 {@code /api/share/**} 上开口子。</p>
 *
 * <p>失效判定（不存在 / 已撤销 / 已过期）由 {@link ShareService} 统一做：meta 回 4001
 * 「这个分享已失效」（信封），thumb 回 <b>HTTP 404</b> —— 与既有 {@code /api/photo/{id}/thumb}
 * 一致，图片标签看不出信封。只读页拿到链接的人不用装 App、不用账号，所以这里
 * <b>不读也不写任何用户身份</b>，也不会往 {@code pr_user} 里建匿名用户。</p>
 */
@RestController
@RequestMapping("/api/pub/share")
@RequiredArgsConstructor
public class PublicShareController {

    private final ShareService shareService;

    /**
     * 只读页的卡片数据（日期 / 城市 / 文案 / 冲印风格三件套 / 公开缩略图地址）。
     *
     * <p>成功时浏览量 +1（一次「打开展示」一次）；失效 → 4001「这个分享已失效」。</p>
     */
    @GetMapping("/{key}")
    public ApiResponse<ShareDtos.PublicShareResp> view(@PathVariable String key) {
        return ApiResponse.ok(shareService.publicView(key));
    }

    /**
     * 公开缩略图字节：有效 → {@code 200 image/jpeg}；无效 / 照片已删 / 字节缺失 → <b>固定 404</b>
     * （不泄露 key 或照片的存在性）。
     *
     * <p>{@code Cache-Control: no-store}：链接是可撤销的（撤销后必须立刻拿不到图），
     * 所以不让浏览器 / 代理缓存这份字节（既有 {@code /api/photo/{id}/thumb} 的口径不受影响）。</p>
     */
    @GetMapping("/{key}/thumb")
    public ResponseEntity<byte[]> thumb(@PathVariable String key) {
        byte[] bytes = shareService.publicThumb(key);
        if (bytes == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .header("Cache-Control", "no-store")
                .body(bytes);
    }
}
