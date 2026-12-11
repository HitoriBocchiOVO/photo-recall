package com.ysj.photorecall.job;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 推送 Job：每晚 20:00 给当天已算出回忆的用户推一条。
 *
 * <p>幂等靠 {@code pr_memory_push.pushed_at}：有值的跳过，所以重跑安全。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "recall.job.enabled", havingValue = "true")
public class MemoryPushJob {

    @Scheduled(cron = "${recall.job.memory-push-cron:0 0 20 * * ?}")
    public void push() {
        // TODO 阶段 2 任务 2-2：取当天 pushed_at 为空的记录 → 推送 → 回写 pushed_at
        log.info("[Job] 那年今日推送开始（骨架阶段：未实现）");
    }
}
