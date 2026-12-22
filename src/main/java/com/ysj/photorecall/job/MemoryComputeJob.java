package com.ysj.photorecall.job;

import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.service.PhotoService;
import com.ysj.photorecall.service.RecallPopupService;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 回忆预计算 Job：每晚 00:30 为活跃用户算好"今天该看哪些旧照片"，写 pr_memory_push。
 *
 * <p>为什么必须预计算：用户点开要 O(1)，不能实时跨年扫表（见决策 D-003）。计算口径全部在
 * {@link PhotoService#computeMemoryForDay(LocalDate)} 里，本类只负责「定时 + 日志 + 兜异常」——
 * 这样定时、启动补偿、admin 手动触发三条入口跑的是同一份逻辑，口径不会漂移。</p>
 *
 * <p>默认关闭（{@code recall.job.enabled=false}），本地开发不跑定时。</p>
 *
 * <p>异常为什么要吞：{@code @Scheduled} 方法里抛异常只会被 Spring 记一条日志，本次触发就结束了；
 * 这里显式 catch 只是为了打出「这次没算成、等下一次 / 等启动补偿补」的明确日志。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "recall.job.enabled", havingValue = "true")
public class MemoryComputeJob {

    private final PhotoService photoService;

    @Scheduled(cron = "${recall.job.memory-compute-cron:0 30 0 * * ?}")
    public void compute() {
        // 「今天」走东八区口径，与弹窗 key / ttl / 读路径（/api/memory/today）保持一致（CR MINOR-1）
        LocalDate today = RecallPopupService.today();
        try {
            PhotoDtos.MemoryComputeResp resp = photoService.computeMemoryForDay(today);
            log.info("[Job] 回忆预计算完成 day={} active={} written={}",
                    resp.day(), resp.activeUsers(), resp.written());
        } catch (Exception e) {
            log.warn("[Job] 回忆预计算失败 day={}（等启动补偿或 admin 手动触发补齐）: {}",
                    today, e.getMessage(), e);
        }
    }
}
