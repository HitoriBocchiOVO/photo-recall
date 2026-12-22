package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.service.PhotoService;
import com.ysj.photorecall.service.RecallPopupService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/**
 * 那年今日（契约见 03-API §4）。
 *
 * <p>MVP 阶段直接实时查（数据量小）；阶段 2 再上 PR 预计算物化表（决策 D-003）。
 * 关键是<b>空的时候不返回"空页面"</b>：顺延到最近有照片的一天，并把那天告诉前端。</p>
 */
@RestController
@RequiredArgsConstructor
public class MemoryController {

    private final PhotoService photoService;

    @GetMapping("/api/memory/today")
    public ApiResponse<PhotoDtos.MemoryResp> today(@RequestAttribute("pr_user_id") long userId) {
        // 「今天」统一走东八区口径（与弹窗 key / 预计算目标日同一时区，见 CR MINOR-1）
        return ApiResponse.ok(photoService.memory(userId, RecallPopupService.today()));
    }

    /**
     * 首页「那年今日」弹窗：每次进首页调一次，服务端决定这次弹不弹。
     *
     * <p>无 body、无入参：文案素材（几年前的今天 / 城市 / 张数）由后端按「往年同月同日最近一年那批」算好，
     * 前端只负责渲染（口径见 SPEC 2026-12-22 §0 第 4 条）。</p>
     *
     * <p><b>每天每用户最多弹一次</b>：占位在 Redis（{@code recall:popup:{userId}:{yyyyMMdd}}，
     * 到东八区次日 0 点后失效），同一天第二次调返回 {@code show=false}；Redis 不可用时也是
     * {@code show=false}（fail-closed，不弹、不报错）。今天没有往年同月同日回忆的用户同样
     * {@code show=false}，且不占 key。</p>
     */
    @PostMapping("/api/memory/popup/claim")
    public ApiResponse<PhotoDtos.RecallPopupResp> claimPopup(@RequestAttribute("pr_user_id") long userId) {
        // 与 Redis key / ttl 的时区锚点一致：day 就是东八区的今天
        return ApiResponse.ok(photoService.claimRecallPopup(userId, RecallPopupService.today()));
    }

    /** 客户端上报"已展示"，阶段 2 接统计时用；当前只做成功应答，不落库。 */
    @PostMapping("/api/memory/push/ack")
    public ApiResponse<Void> ack(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok();
    }
}
