package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.service.PhotoService;
import java.time.LocalDate;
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
        return ApiResponse.ok(photoService.memory(userId, LocalDate.now()));
    }

    /** 客户端上报"已展示"，阶段 2 接统计时用；当前只做成功应答，不落库。 */
    @PostMapping("/api/memory/push/ack")
    public ApiResponse<Void> ack(@RequestAttribute("pr_user_id") long userId) {
        return ApiResponse.ok();
    }
}
