package com.ysj.photorecall.job;

import com.ysj.photorecall.dto.PhotoDtos;
import com.ysj.photorecall.service.PhotoService;
import com.ysj.photorecall.service.RecallPopupService;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 漏跑补偿：应用启动完成后，把最近 4 天（{@code today-3 .. today} 含两端）的回忆预计算重跑一遍。
 *
 * <p>为什么需要：定时 Job 只在 00:30 跑一次，进程被重启 / 发布 / 机器睡眠错过那一刻，
 * 当天整天就没有物化行（{@code /api/memory/today} 会落回实时查询，功能不坏但变慢，
 * {@code claim} 也不依赖物化所以还能弹，见 SPEC §0 第 6 条）。补跑用幂等 upsert，
 * 已经算过的日子重算一遍只是覆盖同样的内容。</p>
 *
 * <p>为什么连跑 4 天而不是只补今天：漏跑往往不止漏一天（比如连着重启两天），
 * 往回 3 天能把「昨天的回忆」也补上（admin 手动查某天、以及将来做「补看」时都需要）。</p>
 *
 * <p>开关与定时 Job 同一个：{@code recall.job.enabled=true} 才跑；默认 false（本地开发不起 Job，
 * 启动不连 DB 做额外查询）。<b>任何一天失败都只 warn，不阻断启动</b> —— 补偿是锦上添花，
 * 不能因为预计算挂了服务起不来。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "recall.job.enabled", havingValue = "true")
public class MemoryCompensateRunner implements ApplicationRunner {

    /** 往回补多少天：today-3 .. today（含两端）。 */
    private static final int COMPENSATE_DAYS = 3;

    private final PhotoService photoService;

    @Override
    public void run(ApplicationArguments args) {
        // 「今天」走东八区口径，与定时 Job / 弹窗 / 读路径同一天（CR MINOR-1）；today-3 起点随之确定
        LocalDate today = RecallPopupService.today();
        log.info("[补偿] 启动补偿开始：{}=..={}", today.minusDays(COMPENSATE_DAYS), today);
        for (int back = COMPENSATE_DAYS; back >= 0; back--) {
            LocalDate day = today.minusDays(back);
            try {
                PhotoDtos.MemoryComputeResp resp = photoService.computeMemoryForDay(day);
                log.info("[补偿] day={} active={} written={}",
                        resp.day(), resp.activeUsers(), resp.written());
            } catch (Exception e) {
                // 不阻断启动：单天失败只记 warn，其余日子继续
                // 带异常对象：message 可能为 null，只打 message 会得到一条空 warn（NIT-4）
                log.warn("[补偿] day={} 计算失败（已跳过）", day, e);
            }
        }
        log.info("[补偿] 启动补偿结束");
    }
}
