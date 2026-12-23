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
 * <p>匿名（"设备即用户"）口径与首版完全一致；账号体系是可选的叠加层
 * （SPEC 2026-12-23）：账号用户登出时会把 {@code device_id} 置 NULL，
 * 此后同一个 deviceId 再调本接口会得到一个新的匿名 userId。</p>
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
        // 幂等：同一个 deviceId 永远映射到同一个 userId（匿名用户的行）。
        // 注意：登出过的账号行 device_id 是 NULL（见 UserDao.detachDevice），所以这里查不到 →
        // 会新建一个匿名用户，这正是"退出登录 → 新的空会话"要的效果。
        UserDao.UserRow row = userDao.findByDeviceId(deviceId).orElse(null);
        long userId;
        int epoch;
        if (row == null) {
            userId = userDao.insert(deviceId);
            epoch = 0; // 新行的 token_epoch 由 DB 默认值 0 兜底（UserDao.insert 不碰这一列）
            log.info("[设备] 新用户 userId={} deviceId={}", userId, deviceId);
        } else {
            userId = row.id();
            epoch = row.tokenEpoch();
        }
        userDao.touch(deviceId);
        return ApiResponse.ok(new PhotoDtos.DeviceResp(userId, tokenService.issue(userId, epoch)));
    }

    @PostMapping("/heartbeat")
    public ApiResponse<Void> heartbeat(@RequestAttribute("pr_user_id") long userId) {
        // 活跃标记用于"回忆预计算只跑活跃用户"，这里只更新 last_open
        userDao.touchById(userId);
        return ApiResponse.ok();
    }
}
