package com.ysj.photorecall.job;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 回忆预计算 Job：每晚 00:30 为活跃用户算好"今天该看哪些旧照片"，写 pr_memory_push。
 *
 * <p>为什么必须预计算：用户点开要 O(1)，不能实时跨年扫表（见决策 D-003）。</p>
 * <p>默认关闭（{@code recall.job.enabled=false}），本地开发不跑定时。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "recall.job.enabled", havingValue = "true")
public class MemoryComputeJob {

    @Scheduled(cron = "${recall.job.memory-compute-cron:0 30 0 * * ?}")
    public void compute() {
        // TODO 阶段 2 任务 2-1：查活跃用户 → 算同月同日照片集 → 写 pr_memory_push（唯一键幂等）
        log.info("[Job] 回忆预计算开始（骨架阶段：未实现）");
    }
}
