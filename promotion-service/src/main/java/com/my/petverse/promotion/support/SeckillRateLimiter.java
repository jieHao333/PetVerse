package com.my.petverse.promotion.support;

import com.my.petverse.promotion.constants.PromotionConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 秒杀接口防刷限流器（用户 + 活动商品维度，秒级固定窗口）
 * <p>
 * 秒杀请求在进入 Lua 预扣前先过这一层，挡掉同一用户的连点与脚本刷单，
 * 避免无效请求占用 Redis 单线程与 Lua 执行时间。
 * <p>
 * 窗口实现为「INCR + EXPIRE 1 秒」，Redis 不可用时放行（限流是保护手段，
 * 不应因限流器自身故障而让正常用户全部失败）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillRateLimiter {

    private final StringRedisTemplate redisTemplate;

    /** 单用户单活动商品每秒允许的请求数 */
    @Value("${petverse.seckill.rate-limit-per-second:2}")
    private int limitPerSecond;

    /**
     * 尝试获取请求许可
     *
     * @return true 表示允许通过，false 表示触发限流
     */
    public boolean tryAcquire(Long userId, Long activityId, Long productId) {
        String key = PromotionConstants.SECKILL_RATE_LIMIT_KEY_PREFIX
                + userId + ":" + activityId + ":" + productId;
        try {
            Long count = redisTemplate.opsForValue().increment(key);
            if (count == null) {
                return true;
            }
            if (count == 1L) {
                redisTemplate.expire(key, Duration.ofSeconds(1));
            }
            return count <= limitPerSecond;
        } catch (Exception e) {
            // 限流器故障时放行，不因保护手段失效而中断正常业务
            log.warn("秒杀限流器异常，放行请求，userId={}, activityId={}", userId, activityId, e);
            return true;
        }
    }
}
