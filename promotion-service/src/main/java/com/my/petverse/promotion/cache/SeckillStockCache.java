package com.my.petverse.promotion.cache;

import com.my.petverse.common.entity.promotion.Activity;
import com.my.petverse.common.entity.promotion.ActivityItem;
import com.my.petverse.promotion.constants.PromotionConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_ACTIVITY_PRICE;
import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_BEGIN_TIME;
import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_END_TIME;
import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_LIMIT_PER_USER;
import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_MSG;
import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_ORDER_ID;
import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_STATUS;
import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_STOCK;
import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_USER_ID;

/**
 * 秒杀活动库存缓存（基础设施层组件）
 * <p>
 * 只负责 Redis 侧的库存、限购与结果读写，不含任何业务判断，也不依赖任何业务服务。
 * 之所以单独成类而不是塞进某个 Service：活动域（发布预热、下线清理）与秒杀域（预扣、回补）
 * 都要用它，若把它做成 Service 并被两方互相注入，就会形成循环依赖；
 * 作为被依赖的底层设施，依赖方向天然单向。
 * <p>
 * 依赖方向：ActivityService → SeckillStockCache ← SeckillService
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillStockCache {

    private final StringRedisTemplate redisTemplate;

    /** 元与分的换算倍数 */
    private static final BigDecimal CENT_RATE = BigDecimal.valueOf(100);

    private static final RedisScript<Long> SECKILL_DEDUCT_SCRIPT;

    private static final RedisScript<Long> SECKILL_RELEASE_SCRIPT;

    static {
        SECKILL_DEDUCT_SCRIPT = RedisScript.of(new ClassPathResource("lua/seckill_deduct.lua"), Long.class);
        SECKILL_RELEASE_SCRIPT = RedisScript.of(new ClassPathResource("lua/seckill_release.lua"), Long.class);
    }

    /**
     * 批量预热活动商品到 Redis（幂等，可重复调用）
     * <p>
     * 以「活动商品」为粒度写入时间窗、活动库存、限购数与活动价，TTL 到活动结束后一天自动淘汰。
     * 已在 Redis 中的商品不会被覆盖：Redis 库存可能已因预扣而小于 DB 库存，
     * 重写会把已经卖出去的库存「复活」，造成超卖
     */
    public void preheat(Activity activity, List<ActivityItem> items) {
        if (activity == null || items == null || items.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis() / 1000;
        long beginEpoch = toEpochSecond(activity.getBeginTime());
        long endEpoch = toEpochSecond(activity.getEndTime());
        // 已结束的活动无需预热
        if (endEpoch <= now) {
            return;
        }
        long ttlSeconds = endEpoch - now + PromotionConstants.SECKILL_RELEASED_TTL_SECONDS;
        try {
            int written = 0;
            for (ActivityItem item : items) {
                if (writeItemIfAbsent(activity, item, beginEpoch, endEpoch, ttlSeconds)) {
                    written++;
                }
            }
            if (written > 0) {
                log.info("秒杀活动预热完成，activityId={}, itemCount={}, newlyPreheated={}",
                        activity.getId(), items.size(), written);
            }
        } catch (Exception e) {
            // 预热失败仅告警，不阻塞活动；预热任务下一轮会按商品补写
            log.error("秒杀活动预热失败，activityId={}", activity.getId(), e);
        }
    }

    /**
     * 预热单个活动商品（商家报名秒杀商品后立即调用）
     * <p>
     * 报名是「活动发布之后」新增商品的入口：若预热只按活动做一次性标记，
     * 后报名的商品会永远拿不到 Redis 活动库存，用户抢购时 Lua 直接返回 1（未预热），
     * 前端只能看到「活动繁忙，请稍后再试」
     */
    public void preheatItem(Activity activity, ActivityItem item) {
        if (activity == null || item == null) {
            return;
        }
        long now = System.currentTimeMillis() / 1000;
        long endEpoch = toEpochSecond(activity.getEndTime());
        // 已结束的活动无需预热
        if (endEpoch <= now) {
            return;
        }
        long ttlSeconds = endEpoch - now + PromotionConstants.SECKILL_RELEASED_TTL_SECONDS;
        try {
            boolean written = writeItemIfAbsent(activity, item, toEpochSecond(activity.getBeginTime()),
                    endEpoch, ttlSeconds);
            if (written) {
                log.info("秒杀商品预热完成，activityId={}, productId={}, stock={}",
                        activity.getId(), item.getProductId(), item.getStock());
            }
        } catch (Exception e) {
            log.error("秒杀商品预热失败，activityId={}, productId={}",
                    activity.getId(), item.getProductId(), e);
        }
    }

    /** 写入单个活动商品的预热数据；key 已存在时跳过并返回 false（保留已预扣的库存） */
    private boolean writeItemIfAbsent(Activity activity, ActivityItem item,
                                      long beginEpoch, long endEpoch, long ttlSeconds) {
        String key = itemKey(activity.getId(), item.getProductId());
        if (Boolean.TRUE.equals(redisTemplate.hasKey(key))) {
            return false;
        }
        Map<String, String> hash = new HashMap<>(5);
        hash.put(FIELD_BEGIN_TIME, String.valueOf(beginEpoch));
        hash.put(FIELD_END_TIME, String.valueOf(endEpoch));
        hash.put(FIELD_STOCK, String.valueOf(item.getStock() == null ? 0 : item.getStock()));
        hash.put(FIELD_LIMIT_PER_USER,
                String.valueOf(item.getLimitPerUser() == null ? 1 : item.getLimitPerUser()));
        hash.put(FIELD_ACTIVITY_PRICE,
                String.valueOf(item.getActivityPrice().multiply(CENT_RATE).longValue()));
        redisTemplate.opsForHash().putAll(key, hash);
        redisTemplate.expire(key, ttlSeconds, TimeUnit.SECONDS);
        redisTemplate.expire(userKey(activity.getId(), item.getProductId()), ttlSeconds, TimeUnit.SECONDS);
        return true;
    }

    /**
     * 同步活动库存到 Redis（商家调整活动库存后调用）
     * <p>
     * Redis 是秒杀的预扣基数，不同步会出现「页面显示有库存却抢不到」或超卖；
     * 只改库存字段，不动用户已购计数；商品尚未预热时跳过，等预热任务按 DB 库存写入
     */
    public void syncStock(Long activityId, Long productId, int stock) {
        String key = itemKey(activityId, productId);
        try {
            if (!Boolean.TRUE.equals(redisTemplate.hasKey(key))) {
                return;
            }
            redisTemplate.opsForHash().put(key, FIELD_STOCK, String.valueOf(Math.max(stock, 0)));
            log.info("秒杀活动库存已同步到 Redis，activityId={}, productId={}, stock={}",
                    activityId, productId, stock);
        } catch (Exception e) {
            log.error("同步秒杀活动库存失败，activityId={}, productId={}", activityId, productId, e);
        }
    }

    /** 清理活动的预热数据（活动下线时调用，避免下线后仍可预扣） */
    public void evict(Long activityId, List<ActivityItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        for (ActivityItem item : items) {
            evictItem(activityId, item.getProductId());
        }
        log.info("清理秒杀活动缓存完成，activityId={}", activityId);
    }

    /** 清理单个商品的预热数据（活动下线时按商品逐个清理） */
    public void evictItem(Long activityId, Long productId) {
        try {
            redisTemplate.delete(itemKey(activityId, productId));
            redisTemplate.delete(userKey(activityId, productId));
        } catch (Exception e) {
            log.error("清理秒杀商品缓存失败，activityId={}, productId={}", activityId, productId, e);
        }
    }

    /**
     * 执行预扣 Lua 脚本：时间窗 / 库存 / 限购三重校验 + 原子扣减
     *
     * @return Lua 返回码，0 表示成功，其余见 {@link PromotionConstants#SECKILL_RESULT_OK} 附近常量
     */
    public int tryDeduct(Long activityId, Long productId, Long userId, int quantity) {
        Long result = redisTemplate.execute(SECKILL_DEDUCT_SCRIPT,
                List.of(itemKey(activityId, productId), userKey(activityId, productId)),
                userId.toString(), String.valueOf(quantity));
        return result == null ? 0 : result.intValue();
    }

    /** 归还预扣库存与限购计数（同一 token 只回补一次，由脚本内 SETNX 保证） */
    public void release(String token, Long userId, Long activityId, Long productId, int quantity) {
        try {
            Long released = redisTemplate.execute(SECKILL_RELEASE_SCRIPT,
                    List.of(itemKey(activityId, productId), userKey(activityId, productId),
                            PromotionConstants.SECKILL_RELEASED_KEY_PREFIX + token),
                    userId.toString(), String.valueOf(quantity),
                    String.valueOf(PromotionConstants.SECKILL_RELEASED_TTL_SECONDS));
            if (released != null && released == 1L) {
                log.info("秒杀库存回补成功，token={}, activityId={}, productId={}, quantity={}",
                        token, activityId, productId, quantity);
            } else {
                log.info("秒杀库存此前已回补，跳过（幂等），token={}", token);
            }
        } catch (Exception e) {
            // 回补失败仅告警，交由对账任务发现偏差后人工校准
            log.error("秒杀库存回补失败，token={}, activityId={}, productId={}", token, activityId, productId, e);
        }
    }

    /**
     * 重置用户已购计数（以订单域实际数据为准的补偿手段）
     * <p>
     * 限购命中时若订单域显示用户实际未达限购（订单已取消但回补计数丢失），
     * 用真实已购数量覆盖 Redis 计数，让用户能正常再次参与；计数为 0 时直接删除该字段
     */
    public void resetUserBought(Long activityId, Long productId, Long userId, int bought) {
        String key = userKey(activityId, productId);
        String field = userId.toString();
        if (bought <= 0) {
            redisTemplate.opsForHash().delete(key, field);
            return;
        }
        redisTemplate.opsForHash().put(key, field, String.valueOf(bought));
    }

    /** 写入秒杀结果（前端轮询用） */
    public void writeResult(String token, Long userId, Long activityId, Long productId,
                            int status, Long orderId, String message) {
        String key = PromotionConstants.SECKILL_RESULT_KEY_PREFIX + token;
        Map<String, String> hash = new HashMap<>(6);
        hash.put(FIELD_STATUS, String.valueOf(status));
        if (userId != null) {
            hash.put(FIELD_USER_ID, String.valueOf(userId));
        }
        if (activityId != null) {
            hash.put("activityId", String.valueOf(activityId));
        }
        if (productId != null) {
            hash.put("productId", String.valueOf(productId));
        }
        if (orderId != null) {
            hash.put(FIELD_ORDER_ID, String.valueOf(orderId));
        }
        if (message != null) {
            hash.put(FIELD_MSG, message);
        }
        redisTemplate.opsForHash().putAll(key, hash);
        redisTemplate.expire(key, PromotionConstants.SECKILL_RESULT_TTL_SECONDS, TimeUnit.SECONDS);
    }

    /** 读取秒杀结果原始 Hash，不存在返回空 Map */
    public Map<Object, Object> readResult(String token) {
        return redisTemplate.opsForHash().entries(PromotionConstants.SECKILL_RESULT_KEY_PREFIX + token);
    }

    /** 活动商品 key */
    private String itemKey(Long activityId, Long productId) {
        return PromotionConstants.SECKILL_ITEM_KEY_PREFIX + activityId + ":" + productId;
    }

    /** 用户已购计数 key */
    private String userKey(Long activityId, Long productId) {
        return PromotionConstants.SECKILL_USER_KEY_PREFIX + activityId + ":" + productId;
    }

    /** LocalDateTime 转秒级时间戳（与 Lua 脚本 redis.call('time') 同单位比较） */
    private long toEpochSecond(LocalDateTime time) {
        return time.atZone(ZoneId.systemDefault()).toInstant().getEpochSecond();
    }
}
