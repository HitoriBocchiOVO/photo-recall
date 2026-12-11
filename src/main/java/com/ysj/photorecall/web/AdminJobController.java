package com.ysj.photorecall.web;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.common.BizException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运维接口（仅内网）：手动补偿 Job 与查当日存储成本。
 *
 * <p>为什么现在就有：预计算与推送都会漏跑，没有手动补偿口，出问题只能改代码重启。</p>
 */
@RestController
public class AdminJobController {

    /** 手动触发某天的回忆预计算（幂等：同一天重复跑不新增行）。 */
    @PostMapping("/api/admin/job/memory-compute")
    public ApiResponse<Void> compute() {
        throw BizException.notImplemented();
    }

    /** 手动触发推送（幂等：pushed_at 有值的跳过）。 */
    @PostMapping("/api/admin/job/memory-push")
    public ApiResponse<Void> push() {
        throw BizException.notImplemented();
    }

    /** 当日新增存储字节（按用户汇总），用来盯成本。 */
    @GetMapping("/api/admin/cost/daily")
    public ApiResponse<Void> costDaily() {
        throw BizException.notImplemented();
    }
}
