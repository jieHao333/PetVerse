package com.my.petverse.promotion.task;

import com.my.petverse.promotion.service.ActivityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 秒杀预热任务：扫描即将开始的秒杀活动，提前把活动库存与时间窗写入 Redis。
 * <p>
 * 预热属于活动生命周期的准备动作，因此调用活动域的方法而非秒杀域：
 * 这样活动域不必依赖秒杀域，两者依赖方向保持单向。
 * <p>
 * 预热幂等（已预热标记 + 重复写入同值），多实例部署时重复执行安全；
 * 预热失败仅告警，不阻塞活动
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ActivityPreheatTask {

    private final ActivityService activityService;

    @Scheduled(fixedDelay = 30_000L, initialDelay = 10_000L)
    public void handleSeckillPreheatJob() {
        try {
            activityService.preheatSeckillActivities();
        } catch (Exception e) {
            // 失败仅记日志，等待下一轮重试；活动开始后若 Redis 无 key，
            // Lua 脚本会返回「活动繁忙」，由预热任务下一轮补写
            log.error("秒杀活动预热任务执行失败", e);
        }
    }
}
