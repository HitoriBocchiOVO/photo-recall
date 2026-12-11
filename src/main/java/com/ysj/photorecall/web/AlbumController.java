package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.common.BizException;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 家庭共享（契约见 03-API §5）。<b>第 3 阶段才启用</b>：单机版没跑通之前不碰权限。
 *
 * <p>先把接口占位，是为了让"权限模型"在表结构里就有位置，不必等到第 3 阶段再改表。</p>
 */
@RestController
public class AlbumController {

    @PostMapping("/api/album/{albumId}/invite")
    public ApiResponse<Void> invite(@PathVariable long albumId) {
        throw BizException.notImplemented();
    }

    @PostMapping("/api/album/join")
    public ApiResponse<Void> join(@RequestBody Map<String, Object> body) {
        throw BizException.notImplemented();
    }

    @GetMapping("/api/album/{albumId}/timeline")
    public ApiResponse<Void> timeline(@PathVariable long albumId) {
        throw BizException.notImplemented();
    }
}
