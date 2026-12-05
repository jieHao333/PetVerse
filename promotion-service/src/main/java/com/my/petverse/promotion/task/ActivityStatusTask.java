package com.my.petverse.promotion.task;

import com.my.petverse.promotion.service.ActivityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 活动状态流转任务：已发布且到开始时间 → 进行中；进行中且过结束时间 → 已结束。
 * 状态更新使用条件更新，多实例部署时重复执行幂等
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ActivityStatusTask {

    private final ActivityService activityService;

    @Scheduled(fixedDelay = 30_000L, initialDelay = 30_000L)
    public void handleActivityStatusJob() {
        try {
            activityService.transferActivityStatus();
        } catch (Exception e) {
            // 失败仅记日志，等待下一轮重试
            log.error("活动状态流转任务执行失败", e);
        }
    }
}
