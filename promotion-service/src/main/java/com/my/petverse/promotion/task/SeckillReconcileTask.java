package com.my.petverse.promotion.task;

import com.my.petverse.common.entity.promotion.Activity;
import com.my.petverse.common.entity.promotion.ActivityItem;
import com.my.petverse.common.enums.ActivityStatus;
import com.my.petverse.common.enums.ActivityType;
import com.my.petverse.promotion.constants.PromotionConstants;
import com.my.petverse.promotion.service.ActivityItemService;
import com.my.petverse.promotion.service.ActivityService;
import com.my.petverse.promotion.utils.PromotionUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 秒杀库存对账任务：比对 Redis 预扣库存与 DB 活动库存，偏差超阈值即告警。
 * <p>
 * <b>只告警不自动修正</b>：Redis 预扣与 DB 落单之间存在在途消息窗口，
 * 自动「以 DB 为准」修正 Redis 会误增库存导致超卖，「以 Redis 为准」又会漏单。
 * 因此偏差交由人工通过管理端库存校准处理。
 * <p>
 * 对账只读 Redis 与 DB，不修改任何数据，多实例部署时重复执行安全
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillReconcileTask {

    private final ActivityService activityService;

    private final ActivityItemService activityItemService;

    private final StringRedisTemplate redisTemplate;

    /** 允许的库存偏差阈值，超过即告警（默认 0，即任何偏差都告警） */
    @Value("${petverse.seckill.reconcile-threshold:0}")
    private int threshold;

    @Scheduled(fixedDelay = 60_000L, initialDelay = 60_000L)
    public void handleSeckillReconcileJob() {
        try {
            List<Activity> activities = activityService.lambdaQuery()
                    .eq(Activity::getType, ActivityType.SECKILL)
                    .in(Activity::getStatus, ActivityStatus.PUBLISHED, ActivityStatus.RUNNING)
                    .list();
            if (PromotionUtils.isEmpty(activities)) {
                return;
            }
            for (Activity activity : activities) {
                reconcileActivity(activity);
            }
        } catch (Exception e) {
            // 失败仅记日志，等待下一轮重试
            log.error("秒杀库存对账任务执行失败", e);
        }
    }

    /** 对账单个活动的全部商品 */
    private void reconcileActivity(Activity activity) {
        List<ActivityItem> items = activityItemService.listByActivityId(activity.getId());
        if (PromotionUtils.isEmpty(items)) {
            return;
        }
        for (ActivityItem item : items) {
            String key = PromotionConstants.SECKILL_ITEM_KEY_PREFIX
                    + activity.getId() + ":" + item.getProductId();
            Object redisStock;
            try {
                redisStock = redisTemplate.opsForHash().get(key, PromotionConstants.FIELD_STOCK);
            } catch (Exception e) {
                log.error("对账读取 Redis 失败，key={}", key, e);
                return;
            }
            // Redis key 不存在（未预热或已过期）时跳过，不属于偏差
            if (redisStock == null) {
                continue;
            }
            int redisValue;
            int dbValue = item.getStock() == null ? 0 : item.getStock();
            try {
                redisValue = Integer.parseInt(redisStock.toString());
            } catch (NumberFormatException e) {
                log.error("对账解析 Redis 库存失败，key={}, value={}", key, redisStock, e);
                continue;
            }
            int diff = Math.abs(redisValue - dbValue);
            if (diff > threshold) {
                // 只告警不修正：偏差可能来自在途消息，人工确认后再通过管理端校准
                log.error("秒杀库存不一致告警，activityId={}, productId={}, redisStock={}, dbStock={}, diff={}",
                        activity.getId(), item.getProductId(), redisValue, dbValue, diff);
            }
        }
    }
}
