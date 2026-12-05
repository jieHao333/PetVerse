package com.my.petverse.promotion.support;

import com.my.petverse.common.exception.BusinessException;
import com.my.petverse.common.result.ResultCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 秒杀熔断器（最小实现，不引入 Sentinel / Resilience4j）
 * <p>
 * 连续失败达到阈值后打开熔断，在熔断窗口内直接快速失败，避免 Redis / MQ 异常期间
 * 大量请求堆积在下游。失败计数使用本地 AtomicInteger：
 * 单实例部署足够，多实例场景下各实例独立熔断，代价是熔断触发稍慢，不影响正确性。
 */
@Slf4j
@Component
public class SeckillCircuitBreaker {

    /** 连续失败次数 */
    private final AtomicInteger failureCount = new AtomicInteger(0);

    /** 熔断恢复时间点（epoch 毫秒），0 表示未熔断 */
    private final AtomicLong openUntil = new AtomicLong(0L);

    /** 触发熔断的连续失败阈值 */
    @Value("${petverse.seckill.circuit-breaker-threshold:10}")
    private int threshold;

    /** 熔断持续时长（毫秒），默认 30 秒 */
    @Value("${petverse.seckill.circuit-breaker-open-ms:30000}")
    private long openMillis;

    /** 熔断期内直接拒绝请求 */
    public void assertAvailable() {
        long until = openUntil.get();
        if (until > 0 && System.currentTimeMillis() < until) {
            throw new BusinessException(ResultCode.INTERNAL_ERROR, "活动繁忙，请稍后再试");
        }
        if (until > 0) {
            // 熔断窗口已过，半开状态：重置计数放行一次探测
            openUntil.compareAndSet(until, 0L);
            failureCount.set(0);
        }
    }

    /** 记录一次成功，重置连续失败计数 */
    public void recordSuccess() {
        if (failureCount.get() > 0) {
            failureCount.set(0);
        }
    }

    /** 记录一次失败，达到阈值则打开熔断 */
    public void recordFailure() {
        int count = failureCount.incrementAndGet();
        if (count >= threshold) {
            long until = System.currentTimeMillis() + openMillis;
            if (openUntil.compareAndSet(0L, until)) {
                log.error("秒杀熔断器已打开，连续失败 {} 次，熔断 {} 毫秒", count, openMillis);
            }
        }
    }
}
