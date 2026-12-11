package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.config.StorageProperties;
import java.time.LocalDateTime;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 健康检查：唯一的"已实现"接口。
 *
 * <p>用途：部署后判断"进程起来了没有、连的是哪套配置"，不暴露任何业务数据。</p>
 */
@RestController
@RequiredArgsConstructor
public class HealthController {

    private final StorageProperties storage;

    @Value("${spring.application.name:photo-recall}")
    private String appName;

    @GetMapping("/api/health")
    public ApiResponse<Map<String, Object>> health() {
        return ApiResponse.ok(Map.of(
                "app", appName,
                "time", LocalDateTime.now().toString(),
                "storageType", storage.getType(),
                "storageRoot", storage.getLocalRoot()
        ));
    }
}
