package com.my.petverse.promotion.service.impl;

import com.my.petverse.common.context.UserContext;
import com.my.petverse.common.dto.promotion.SeckillOrderDTO;
import com.my.petverse.common.entity.promotion.Activity;
import com.my.petverse.common.entity.promotion.ActivityItem;
import com.my.petverse.common.exception.BusinessException;
import com.my.petverse.common.mq.MqEventPublisher;
import com.my.petverse.common.mq.MqTopics;
import com.my.petverse.common.mq.message.SeckillOrderMessage;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.result.ResultCode;
import com.my.petverse.common.vo.promotion.SeckillResultVO;
import com.my.petverse.promotion.cache.SeckillStockCache;
import com.my.petverse.promotion.constants.PromotionConstants;
import com.my.petverse.promotion.feign.ShopOrderClient;
import com.my.petverse.promotion.service.ActivityItemService;
import com.my.petverse.promotion.service.ActivityService;
import com.my.petverse.promotion.service.SeckillService;
import com.my.petverse.promotion.support.SeckillCircuitBreaker;
import com.my.petverse.promotion.support.SeckillRateLimiter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_MSG;
import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_ORDER_ID;
import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_STATUS;
import static com.my.petverse.promotion.constants.PromotionConstants.FIELD_USER_ID;

/**
 * 秒杀服务实现类（交易域）
 * <p>
 * 链路：用户请求 → 接口防刷 → Redis Lua 原子预扣（时间窗/库存/限购）→ 写结果 key →
 * 发 MQ 异步落单 → 立即返回「排队中」+ token，前端凭 token 轮询结果。
 * <p>
 * 设计要点：
 * <ul>
 *   <li>Redis 活动库存由本服务独占，shop-service 不引入 Redis，避免双写职责混乱；</li>
 *   <li>预扣成功但 MQ 发送失败时立即回补 Redis 并报错，不留悬挂预扣；</li>
 *   <li>Redis 不可用时直接拒绝秒杀，不降级到直打 DB，宁可少卖不可雪崩；</li>
 *   <li>结果 key 记录 userId，查询时校验归属，防止越权查看他人秒杀结果。</li>
 * </ul>
 * 依赖方向：本类 → ActivityService（校验活动有效性）→ SeckillStockCache（基础设施），
 * 全程单向，不存在循环依赖
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SeckillServiceImpl implements SeckillService {

    private final ActivityService activityService;

    private final ActivityItemService activityItemService;

    private final SeckillStockCache seckillStockCache;

    private final MqEventPublisher mqEventPublisher;

    private final SeckillRateLimiter rateLimiter;

    private final SeckillCircuitBreaker circuitBreaker;

    /** 商城订单域：限购命中时回查真实已购数量与未支付订单 */
    private final ShopOrderClient shopOrderClient;

    /** 元与分的换算倍数 */
    private static final BigDecimal CENT_RATE = BigDecimal.valueOf(100);

    @Override
    public SeckillResultVO seckill(Long activityId, Long productId, SeckillOrderDTO dto) {
        Long userId = UserContext.getUserId();
        int quantity = dto == null || dto.getQuantity() == null ? 1 : dto.getQuantity();

        // 1.熔断检查：Redis/MQ 连续异常时快速失败，保护下游
        circuitBreaker.assertAvailable();

        // 2.接口防刷：同一用户同一活动商品每秒请求数超限直接拒绝
        if (!rateLimiter.tryAcquire(userId, activityId, productId)) {
            throw new BusinessException(ResultCode.TOO_MANY_REQUESTS, "手速太快了，请稍后再试");
        }

        // 3.校验活动与活动商品（活动类型必须是秒杀）
        Activity activity = activityService.requireSellableActivity(activityId);
        if (!activity.getType().isSeckill()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "该活动不是秒杀活动，请走常规下单流程");
        }
        ActivityItem item = requireActivityItem(activityId, productId);

        // 4.生成幂等 token（落单阶段靠 activity_order_unique 唯一索引兜底）
        String token = UUID.randomUUID().toString().replace("-", "");

        // 5.Redis Lua 原子预扣：时间窗 / 库存 / 限购
        int code;
        try {
            code = seckillStockCache.tryDeduct(activityId, productId, userId, quantity);
        } catch (Exception e) {
            // Redis 异常：拒绝秒杀，不降级到直打 DB（宁可少卖不可雪崩）
            circuitBreaker.recordFailure();
            log.error("秒杀预扣执行失败，activityId={}, productId={}, userId={}", activityId, productId, userId, e);
            throw new BusinessException(ResultCode.INTERNAL_ERROR, "活动繁忙，请稍后再试");
        }
        if (code != PromotionConstants.SECKILL_RESULT_OK) {
            circuitBreaker.recordSuccess();
            // 限购命中：Redis 计数可能因订单取消回补丢失/消息消费失败而偏高，
            // 回查订单域的真实已购数量校准后重试一次，避免用户被永久挡在门外
            if (code == PromotionConstants.SECKILL_RESULT_LIMIT_EXCEEDED) {
                code = resyncLimitAndRetry(activityId, productId, userId, quantity, item);
            }
            if (code != PromotionConstants.SECKILL_RESULT_OK) {
                throw buildLimitOrSeckillException(code, userId, activityId, productId);
            }
        }
        circuitBreaker.recordSuccess();

        // 6.写入结果 key（排队中），前端凭 token 轮询
        try {
            seckillStockCache.writeResult(token, userId, activityId, productId,
                    SeckillResultVO.STATUS_QUEUING, null, null);
        } catch (Exception e) {
            log.error("写入秒杀结果失败，token={}", token, e);
            // 结果 key 写失败时回补预扣并报错，不留无法查询结果的悬挂预扣
            releaseStockQuietly(token, userId, activityId, productId, quantity);
            throw new BusinessException(ResultCode.INTERNAL_ERROR, "活动繁忙，请稍后再试");
        }

        // 7.发 MQ 落单消息；发送失败立即回补 Redis 并报错，不留悬挂预扣
        SeckillOrderMessage message = new SeckillOrderMessage(token, userId, activityId, item.getId(),
                productId, item.getMerchantId(), quantity,
                item.getActivityPrice().multiply(CENT_RATE).longValue());
        boolean sent = mqEventPublisher.publish(MqTopics.SECKILL_ORDER, MqTopics.TAG_SECKILL_CREATE,
                message, "seckill-order:" + token);
        if (!sent) {
            log.error("秒杀落单消息发送失败，回补预扣库存，token={}, activityId={}, productId={}",
                    token, activityId, productId);
            releaseStockQuietly(token, userId, activityId, productId, quantity);
            throw new BusinessException(ResultCode.INTERNAL_ERROR, "活动繁忙，请稍后再试");
        }

        return SeckillResultVO.queuing(token);
    }

    @Override
    public SeckillResultVO queryResult(String token) {
        Long userId = UserContext.getUserId();
        Map<Object, Object> hash;
        try {
            hash = seckillStockCache.readResult(token);
        } catch (Exception e) {
            log.error("查询秒杀结果失败，token={}", token, e);
            throw new BusinessException(ResultCode.INTERNAL_ERROR, "查询失败，请稍后再试");
        }
        if (hash == null || hash.isEmpty()) {
            throw new BusinessException(ResultCode.NOT_FOUND, "秒杀记录不存在或已过期");
        }
        // 校验归属，防止越权查看他人秒杀结果
        Object ownerId = hash.get(FIELD_USER_ID);
        if (ownerId == null || !Objects.equals(Long.parseLong(ownerId.toString()), userId)) {
            throw new BusinessException(ResultCode.FORBIDDEN, "无权查看该秒杀结果");
        }
        SeckillResultVO vo = new SeckillResultVO();
        vo.setToken(token);
        int status = hash.get(FIELD_STATUS) == null ? 0 : Integer.parseInt(hash.get(FIELD_STATUS).toString());
        vo.setStatus(status);
        vo.setStatusDesc(statusDesc(status));
        Object orderId = hash.get(FIELD_ORDER_ID);
        if (orderId != null && !orderId.toString().isBlank()) {
            vo.setOrderId(Long.parseLong(orderId.toString()));
        }
        Object msg = hash.get(FIELD_MSG);
        if (msg != null) {
            vo.setMessage(msg.toString());
        }
        return vo;
    }

    // ---------- 内部方法 ----------

    /** 查询活动商品，不存在则抛异常 */
    private ActivityItem requireActivityItem(Long activityId, Long productId) {
        List<ActivityItem> items = activityItemService.listByActivityId(activityId);
        for (ActivityItem item : items) {
            if (Objects.equals(item.getProductId(), productId)) {
                return item;
            }
        }
        throw new BusinessException(ResultCode.NOT_FOUND, "该商品不在本次秒杀活动范围内");
    }

    /** 静默回补（预扣后流程失败时调用，失败仅记日志） */
    private void releaseStockQuietly(String token, Long userId, Long activityId, Long productId, int quantity) {
        try {
            seckillStockCache.release(token, userId, activityId, productId, quantity);
            // 回补后标记结果为失败，避免前端轮询到空结果
            seckillStockCache.writeResult(token, userId, activityId, productId,
                    SeckillResultVO.STATUS_FAILED, null, "活动繁忙，请稍后再试");
        } catch (Exception e) {
            log.error("秒杀预扣回补失败，token={}", token, e);
        }
    }

    /**
     * 限购命中后回查订单域真实已购数量，必要时校准 Redis 计数并重试一次预扣
     * <p>
     * 场景：用户取消（或超时取消）了秒杀订单，Redis 的「用户已购数量」本应随库存回补一起归还，
     * 但回补消息丢失、Redis 重启或键被清理都会让计数偏高，用户从此再也抢不到（报「已参与过该活动」）。
     * 这里以订单域「未取消订单的已购数量」为准修正计数后再预扣一次：真正达到限购的用户仍会被拒绝，
     * 只是不会因为脏计数被误伤
     *
     * @return 重试后的 Lua 返回码，失败时仍是限购码
     */
    private int resyncLimitAndRetry(Long activityId, Long productId, Long userId, int quantity, ActivityItem item) {
        Integer limit = item.getLimitPerUser();
        if (limit == null || limit <= 0) {
            return PromotionConstants.SECKILL_RESULT_LIMIT_EXCEEDED;
        }
        int bought;
        try {
            Result<Integer> result = shopOrderClient.countActivityPurchased(userId, activityId, productId);
            bought = result == null || result.getData() == null ? 0 : result.getData();
        } catch (Exception e) {
            log.error("限购校准回查已购数量失败，activityId={}, productId={}, userId={}",
                    activityId, productId, userId, e);
            return PromotionConstants.SECKILL_RESULT_LIMIT_EXCEEDED;
        }
        // 订单域也显示已达限购：无需校准，按限购拒绝
        if (bought + quantity > limit) {
            return PromotionConstants.SECKILL_RESULT_LIMIT_EXCEEDED;
        }
        log.info("秒杀限购计数与实际已购不一致，校准后重试，activityId={}, productId={}, userId={}, dbBought={}, quantity={}",
                activityId, productId, userId, bought, quantity);
        try {
            seckillStockCache.resetUserBought(activityId, productId, userId, bought);
            return seckillStockCache.tryDeduct(activityId, productId, userId, quantity);
        } catch (Exception e) {
            log.error("限购校准后重试预扣失败，activityId={}, productId={}, userId={}",
                    activityId, productId, userId, e);
            return PromotionConstants.SECKILL_RESULT_LIMIT_EXCEEDED;
        }
    }

    /** 限购类失败给出可操作提示：还有未支付订单时引导去支付/取消，而不是笼统说已参与过 */
    private BusinessException buildLimitOrSeckillException(int code, Long userId, Long activityId, Long productId) {
        if (code != PromotionConstants.SECKILL_RESULT_LIMIT_EXCEEDED) {
            return toSeckillException(code);
        }
        try {
            Result<Long> pending = shopOrderClient.findPendingOrderId(userId, activityId, productId);
            if (pending != null && pending.getData() != null) {
                return new BusinessException(ResultCode.LIMIT_EXCEEDED,
                        "你还有一笔未支付的秒杀订单，请先完成支付或取消该订单后再参与秒杀");
            }
        } catch (Exception e) {
            log.warn("查询未支付秒杀订单失败，按限购拒绝，userId={}, activityId={}", userId, activityId, e);
        }
        return toSeckillException(code);
    }

    /** Lua 返回码转业务异常 */
    private BusinessException toSeckillException(int code) {
        String message = code >= 1 && code <= PromotionConstants.SECKILL_DEDUCT_ERROR_MSG.length
                ? PromotionConstants.SECKILL_DEDUCT_ERROR_MSG[code - 1]
                : "活动繁忙，请稍后再试";
        return switch (code) {
            case PromotionConstants.SECKILL_RESULT_NOT_START ->
                    new BusinessException(ResultCode.ACTIVITY_NOT_START, message);
            case PromotionConstants.SECKILL_RESULT_ENDED ->
                    new BusinessException(ResultCode.ACTIVITY_ENDED, message);
            case PromotionConstants.SECKILL_RESULT_SOLD_OUT ->
                    new BusinessException(ResultCode.SOLD_OUT, message);
            case PromotionConstants.SECKILL_RESULT_LIMIT_EXCEEDED ->
                    new BusinessException(ResultCode.LIMIT_EXCEEDED, message);
            // 未预热（key 丢失）等情况统一返回「活动繁忙」，不暴露内部状态
            default -> new BusinessException(ResultCode.INTERNAL_ERROR, message);
        };
    }

    /** 状态描述 */
    private String statusDesc(int status) {
        return switch (status) {
            case SeckillResultVO.STATUS_SUCCESS -> "下单成功";
            case SeckillResultVO.STATUS_FAILED -> "下单失败";
            default -> "排队中，请稍候";
        };
    }
}
