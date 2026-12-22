package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.common.BizException;
import com.ysj.photorecall.common.ErrorCode;
import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.service.PhotoService;
import com.ysj.photorecall.service.RecallPopupService;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运维接口（仅内网）：手动补偿 Job 与查当日存储成本。
 *
 * <p>为什么现在就有：预计算与推送都会漏跑，没有手动补偿口，出问题只能改代码重启。</p>
 *
 * <p><b>访问控制（SPEC 2026-12-22 §0 第 9 条）</b>：除了原本的「设备令牌」（AuthInterceptor 已拦
 * {@code /api/**}）之外，这里的每个接口还要求请求头 {@code X-Admin-Token} 等于
 * {@code recall.admin.token}（环境变量 {@code RECALL_ADMIN_TOKEN}）。配置为空时<b>一律拒绝</b>
 * —— 忘了配 env 不能让任何人都能触发预计算。拒绝一律
 * {@code BizException(UNAUTHORIZED, "管理口令无效")}（code=4010）。</p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class AdminJobController {

    /** 日期参数格式：yyyy-MM-dd（ISO，严格 2 位月日）。 */
    private static final DateTimeFormatter DAY = DateTimeFormatter.ISO_LOCAL_DATE;

    private final PhotoService photoService;

    /** 管理接口口令；默认空 = 管理接口全拒（不写默认口令，仓库不落可用的凭据）。 */
    @Value("${recall.admin.token:}")
    private String adminToken;

    /**
     * 手动触发某天的回忆预计算（幂等：同一天重复跑不新增行、不动 {@code pushed_at}）。
     *
     * @param token 管理口令，必须与 {@code recall.admin.token} 相等
     * @param day   可选目标日 {@code yyyy-MM-dd}；缺省（不传或传空）= 今天；格式非法 → 4001
     * @return {@code {day, activeUsers, written}}
     */
    @PostMapping("/api/admin/job/memory-compute")
    public ApiResponse<PhotoDtos.MemoryComputeResp> compute(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestParam(value = "day", required = false) String day) {
        requireAdmin(token);
        LocalDate target = parseDay(day);
        PhotoDtos.MemoryComputeResp resp = photoService.computeMemoryForDay(target);
        log.info("[Admin] 手动预计算 day={} active={} written={}",
                resp.day(), resp.activeUsers(), resp.written());
        return ApiResponse.ok(resp);
    }

    /** 手动触发推送（幂等：pushed_at 有值的跳过）。阶段 2 任务 2-2，本次仍不实现。 */
    @PostMapping("/api/admin/job/memory-push")
    public ApiResponse<Void> push(@RequestHeader(value = "X-Admin-Token", required = false) String token) {
        requireAdmin(token);
        throw BizException.notImplemented();
    }

    /** 当日新增存储字节（按用户汇总），用来盯成本。本次仍不实现。 */
    @GetMapping("/api/admin/cost/daily")
    public ApiResponse<Void> costDaily(@RequestHeader(value = "X-Admin-Token", required = false) String token) {
        requireAdmin(token);
        throw BizException.notImplemented();
    }

    /**
     * 管理口令校验：配置为空或请求头不匹配一律 4010「管理口令无效」。
     *
     * <p>用 {@code equals} 逐字符比而不是 {@code ==}；{@code adminToken.isBlank()} 视为未配置
     * （空串 / 全空格都当没配，避免 {@code RECALL_ADMIN_TOKEN=" "} 变成一个人人能猜的口令）。</p>
     */
    private void requireAdmin(String token) {
        if (adminToken == null || adminToken.isBlank() || !adminToken.equals(token)) {
            log.warn("[Admin] 管理口令校验失败（配置{}空，请求头{}）",
                    adminToken == null || adminToken.isBlank() ? "为" : "非",
                    token == null ? "缺失" : "已带但不匹配");
            throw new BizException(ErrorCode.UNAUTHORIZED, "管理口令无效");
        }
    }

    /** 缺省 = 今天；传了必须是严格 {@code yyyy-MM-dd}，否则 4001。 */
    private static LocalDate parseDay(String day) {
        if (day == null || day.isBlank()) {
            // 「今天」与弹窗 / 定时 Job / 启动补偿同一口径（东八区，见 CR MINOR-1）
            return RecallPopupService.today();
        }
        try {
            return LocalDate.parse(day.trim(), DAY);
        } catch (DateTimeParseException e) {
            throw BizException.param("day 格式应为 yyyy-MM-dd");
        }
    }
}
