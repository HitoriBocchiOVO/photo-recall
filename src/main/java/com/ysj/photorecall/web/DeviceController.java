package com.ysj.photorecall.web;

import com.ysj.photorecall.auth.TokenService;
import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.dao.UserDao;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.web.dto.DeviceRegisterReq;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 设备即用户：同一 deviceId → 同一 userId + 长效令牌（默认 30 天）。
 *
 * <p>换手机 = 换用户，这是首版的已知取舍（家庭共享阶段再补账号绑定）。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/device")
@RequiredArgsConstructor
public class DeviceController {

    private final UserDao userDao;
    private final TokenService tokenService;

    @PostMapping("/register")
    public ApiResponse<PhotoDtos.DeviceResp> register(@Valid @RequestBody DeviceRegisterReq req) {
        String deviceId = req.deviceId().trim();
        long userId = userDao.findByDeviceId(deviceId)
                .map(UserDao.UserRow::id)
                .orElseGet(() -> {
                    long id = userDao.insert(deviceId);
                    log.info("[设备] 新用户 userId={} deviceId={}", id, deviceId);
                    return id;
                });
        userDao.touch(deviceId);
        return ApiResponse.ok(new PhotoDtos.DeviceResp(userId, tokenService.issue(userId)));
    }

    @PostMapping("/heartbeat")
    public ApiResponse<Void> heartbeat(@RequestAttribute("pr_user_id") long userId) {
        // 活跃标记用于"回忆预计算只跑活跃用户"，这里只更新 last_open
        userDao.touchById(userId);
        return ApiResponse.ok();
    }
}
