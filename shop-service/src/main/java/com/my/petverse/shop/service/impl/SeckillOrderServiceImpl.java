package com.my.petverse.shop.service.impl;

import com.my.petverse.common.dto.promotion.ActivityOrderUniqueDTO;
import com.my.petverse.common.entity.shop.Merchant;
import com.my.petverse.common.entity.shop.Product;
import com.my.petverse.common.entity.shop.ShopOrder;
import com.my.petverse.common.entity.shop.ShopOrderItem;
import com.my.petverse.common.enums.OrderStatus;
import com.my.petverse.common.enums.OrderType;
import com.my.petverse.common.enums.PickupType;
import com.my.petverse.common.exception.BusinessException;
import com.my.petverse.common.mq.MqEventPublisher;
import com.my.petverse.common.mq.MqTopics;
import com.my.petverse.common.mq.message.OrderTimeoutMessage;
import com.my.petverse.common.mq.message.SeckillOrderMessage;
import com.my.petverse.common.mq.message.SeckillReleaseMessage;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.result.ResultCode;
import com.my.petverse.common.vo.promotion.SeckillResultVO;
import com.my.petverse.shop.feign.PromotionFeignClient;
import com.my.petverse.shop.mapper.MerchantMapper;
import com.my.petverse.shop.mapper.ProductMapper;
import com.my.petverse.shop.mapper.ShopOrderItemMapper;
import com.my.petverse.shop.mapper.ShopOrderMapper;
import com.my.petverse.shop.service.SeckillOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 秒杀落单服务实现类
 * <p>
 * 由 {@code SeckillOrderConsumer} 消费 seckill-order 消息后调用。
 * Redis 预扣已在 promotion-service 完成，此处负责 DB 侧最终兜底：
 * <ol>
 *   <li>抢占幂等记录（activity_order_unique 唯一索引，重复投递安全）；</li>
 *   <li>条件扣减活动库存（stock &gt;= quantity 才更新，DB 防超卖兜底）；</li>
 *   <li>创建秒杀订单与明细（金额按消息中的活动价）；</li>
 *   <li>发支付超时延迟消息；</li>
 *   <li>落单失败时发 seckill-release 消息回补 Redis 预扣。</li>
 * </ol>
 * <p>
 * 秒杀与优惠券互斥，因此不核销优惠券、不需要 Seata 全局事务，只用本地事务，
 * 降低开销与失败面。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SeckillOrderServiceImpl implements SeckillOrderService {

    private final ShopOrderMapper orderMapper;

    private final ShopOrderItemMapper orderItemMapper;

    private final ProductMapper productMapper;

    private final MerchantMapper merchantMapper;

    private final PromotionFeignClient promotionFeignClient;

    private final MqEventPublisher mqEventPublisher;

    /** 元与分的换算倍数 */
    private static final BigDecimal CENT_RATE = BigDecimal.valueOf(100);

    /** 秒杀订单支付超时时长（分钟），默认 10 分钟；需与 OrderServiceImpl 的秒杀超时配置保持一致 */
    @Value("${petverse.seckill.pay-timeout-minutes:10}")
    private int seckillPayTimeoutMinutes;

    /** 延迟消息档位 → 分钟数映射（与 OrderServiceImpl 的档位表保持一致） */
    private static final int[][] DELAY_LEVEL_MINUTES = {
            {5, 1}, {6, 2}, {7, 3}, {8, 4}, {9, 5}, {10, 6}, {11, 7},
            {12, 8}, {13, 9}, {14, 10}, {15, 20}, {16, 30}, {17, 60}, {18, 120}
    };

    /** 订单号时间前缀格式 */
    private static final DateTimeFormatter ORDER_NO_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private static final SecureRandom RANDOM = new SecureRandom();

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long createOrderFromSeckill(SeckillOrderMessage msg) {
        // 1.抢占幂等记录（唯一索引冲突即表示重复投递）
        ActivityOrderUniqueDTO uniqueDTO = new ActivityOrderUniqueDTO()
                .setActivityId(msg.getActivityId())
                .setUserId(msg.getUserId())
                .setProductId(msg.getProductId())
                .setQuantity(msg.getQuantity())
                .setToken(msg.getToken());
        Boolean acquired = callPromotion(() -> promotionFeignClient.tryAcquireOrderUnique(uniqueDTO));
        if (!Boolean.TRUE.equals(acquired)) {
            // 已存在记录：重复投递，取回已创建的订单 id 后幂等返回
            ActivityOrderUniqueDTO existing = callPromotion(() ->
                    promotionFeignClient.queryOrderUnique(msg.getActivityId(), msg.getUserId(), msg.getProductId()));
            if (existing != null && existing.getOrderId() != null) {
                ShopOrder existingOrder = orderMapper.selectById(existing.getOrderId());
                boolean cancelled = existingOrder == null
                        || Objects.equals(existingOrder.getStatus(), OrderStatus.CANCELLED.getCode());
                if (!cancelled) {
                    log.info("秒杀落单重复投递，幂等返回已有订单，orderId={}, token={}",
                            existing.getOrderId(), msg.getToken());
                    // 本次预扣是多余的：回补 Redis 库存与限购计数，并把本次 token 的结果指向已有订单
                    releaseDuplicateReservation(msg, existing.getOrderId());
                    return existing.getOrderId();
                }
                // 原订单已取消（用户取消 / 支付超时）：幂等记录只是历史，清理后按新 token 重新落单，
                // 否则用户重新秒杀会拿到那笔已取消的订单，等于被剥夺了再次参与的权利
                log.info("秒杀原订单已取消，释放幂等记录后重新落单，oldOrderId={}, newToken={}",
                        existing.getOrderId(), msg.getToken());
                callPromotion(() -> promotionFeignClient.releaseOrderUnique(
                        msg.getActivityId(), msg.getUserId(), msg.getProductId()));
                Boolean reacquired = callPromotion(() -> promotionFeignClient.tryAcquireOrderUnique(uniqueDTO));
                if (!Boolean.TRUE.equals(reacquired)) {
                    log.error("秒杀幂等记录释放后仍抢占失败，放弃本次落单，token={}", msg.getToken());
                    releaseAndMarkFailed(msg, "活动繁忙，请稍后再试");
                    return null;
                }
            } else {
                // 记录存在但订单未回填（上次落单中途失败）：继续尝试落单，由唯一索引兜底不重复
                log.warn("秒杀幂等记录存在但订单未回填，重试落单，token={}", msg.getToken());
            }
        }

        // 2.校验商品与店铺
        Product product = productMapper.selectById(msg.getProductId());
        if (product == null || product.getStatus() == null || product.getStatus() != 1) {
            releaseAndMarkFailed(msg, "商品已下架或不存在");
            return null;
        }
        Merchant merchant = merchantMapper.selectById(product.getMerchantId());
        if (merchant == null || merchant.isBanned() || merchant.isWithdrawing()
                || merchant.getStatus() == null || merchant.getStatus() != 1) {
            releaseAndMarkFailed(msg, "店铺已打烊或不可售");
            return null;
        }

        // 3.条件扣减活动库存（DB 防超卖兜底）
        Boolean deducted = callPromotion(() -> promotionFeignClient.deductActivityStock(
                msg.getActivityItemId(), msg.getQuantity()));
        if (!Boolean.TRUE.equals(deducted)) {
            // Redis 与 DB 库存不一致导致的少卖：回补 Redis 预扣并标记失败
            log.warn("秒杀活动库存 DB 扣减失败（Redis 与 DB 不一致），activityItemId={}, token={}",
                    msg.getActivityItemId(), msg.getToken());
            releaseAndMarkFailed(msg, "手慢了，商品已售罄");
            return null;
        }

        // 4.创建秒杀订单（金额按活动价，不使用优惠券）
        BigDecimal activityPrice = BigDecimal.valueOf(msg.getActivityPriceCent(), 2);
        BigDecimal totalAmount = activityPrice.multiply(BigDecimal.valueOf(msg.getQuantity()));
        ShopOrder order = new ShopOrder();
        order.setOrderNo(generateOrderNo());
        order.setUserId(msg.getUserId());
        order.setMerchantId(merchant.getId());
        order.setStatus(OrderStatus.PENDING_PAYMENT.getCode());
        order.setOrderType(OrderType.SECKILL.getValue());
        order.setActivityId(msg.getActivityId());
        order.setActivityItemId(msg.getActivityItemId());
        order.setPickupType(PickupType.SELF_PICKUP.getCode());
        order.setTotalAmount(totalAmount);
        order.setDiscountAmount(BigDecimal.ZERO);
        order.setPayAmount(totalAmount);
        orderMapper.insert(order);

        ShopOrderItem item = new ShopOrderItem();
        item.setOrderId(order.getId());
        item.setProductId(product.getId());
        item.setProductName(product.getName());
        item.setProductImage(product.getImageUrl());
        item.setPrice(activityPrice);
        item.setQuantity(msg.getQuantity());
        item.setAmount(totalAmount);
        orderItemMapper.insert(item);

        // 5.回填幂等记录的订单 id
        callPromotion(() -> {
            promotionFeignClient.fillOrderId(msg.getActivityId(), msg.getUserId(),
                    msg.getProductId(), order.getId());
            return null;
        });

        // 6.写入秒杀结果（成功），供前端轮询
        markResult(msg, SeckillResultVO.STATUS_SUCCESS, order.getId(), null);

        // 7.事务提交后发支付超时延迟消息，到期未支付自动取消并回补库存
        int[] delay = resolveSeckillPayTimeoutDelay();
        mqEventPublisher.publishDelayedAfterCommit(MqTopics.ORDER_TIMEOUT, MqTopics.TAG_ORDER_TIMEOUT,
                new OrderTimeoutMessage(order.getId()), "order-timeout:" + order.getId(),
                delay[0]);

        log.info("秒杀落单成功，orderId={}, userId={}, activityId={}, productId={}",
                order.getId(), msg.getUserId(), msg.getActivityId(), msg.getProductId());
        return order.getId();
    }

    // ---------- 内部方法 ----------

    /** 发库存回补消息并标记秒杀结果为失败 */
    private void releaseAndMarkFailed(SeckillOrderMessage msg, String reason) {
        SeckillReleaseMessage release = new SeckillReleaseMessage(msg.getToken(), msg.getUserId(),
                msg.getActivityId(), msg.getProductId(), msg.getQuantity(), null,
                SeckillReleaseMessage.REASON_CREATE_FAILED);
        // 回补 Redis 预扣（幂等：同一 token 只回补一次）
        mqEventPublisher.publish(MqTopics.SECKILL_RELEASE, MqTopics.TAG_SECKILL_RELEASE,
                release, "seckill-release:" + msg.getToken());
        // DB 侧活动库存若已扣减需回补（此处未扣减成功，无需回补 DB）
        markResult(msg, SeckillResultVO.STATUS_FAILED, null, reason);
    }

    /**
     * 重复投递时回补本次多余的 Redis 预扣，并把本次 token 的结果指向已有订单
     * <p>
     * 同一个用户可以并发提交出多个 token（快速连点/多标签页），落单只会成一笔订单，
     * 多余的预扣必须归还，否则活动库存会被凭空吃掉
     */
    private void releaseDuplicateReservation(SeckillOrderMessage msg, Long orderId) {
        SeckillReleaseMessage release = new SeckillReleaseMessage(msg.getToken(), msg.getUserId(),
                msg.getActivityId(), msg.getProductId(), msg.getQuantity(), orderId,
                SeckillReleaseMessage.REASON_CREATE_FAILED);
        mqEventPublisher.publish(MqTopics.SECKILL_RELEASE, MqTopics.TAG_SECKILL_RELEASE,
                release, "seckill-release:" + msg.getToken());
        markResult(msg, SeckillResultVO.STATUS_SUCCESS, orderId, null);
    }

    /** 写入秒杀结果，失败仅记日志（不影响落单主流程） */
    private void markResult(SeckillOrderMessage msg, int status, Long orderId, String message) {
        try {
            promotionFeignClient.markSeckillResult(msg.getToken(), msg.getUserId(), status, orderId, message);
        } catch (Exception e) {
            log.error("写入秒杀结果失败，token={}, status={}", msg.getToken(), status, e);
        }
    }

    /** 调用 promotion-service 内部接口，统一处理 Result 包装与异常 */
    private <T> T callPromotion(Supplier<Result<T>> supplier) {
        Result<T> result;
        try {
            result = supplier.get();
        } catch (Exception e) {
            log.error("调用 promotion-service 内部接口失败", e);
            throw new BusinessException(ResultCode.INTERNAL_ERROR, "活动服务不可用，请稍后重试");
        }
        if (result == null || result.getCode() != ResultCode.SUCCESS.getCode()) {
            throw new BusinessException(ResultCode.INTERNAL_ERROR, "活动服务返回异常，请稍后重试");
        }
        return result.getData();
    }

    /** 订单号：时间戳 + 6 位随机数字 */
    private String generateOrderNo() {
        return LocalDateTime.now().format(ORDER_NO_FORMAT) + String.format("%06d", RANDOM.nextInt(1000000));
    }

    /**
     * 解析秒杀订单的支付超时档位：取分钟数 ≥ 配置值的第一个档位，
     * 必须与 OrderServiceImpl.resolveSeckillPayTimeoutDelay 保持一致，
     * 否则延迟消息到期时间与支付接口的惰性超时判断会出现偏差
     */
    private int[] resolveSeckillPayTimeoutDelay() {
        for (int[] item : DELAY_LEVEL_MINUTES) {
            if (item[1] >= seckillPayTimeoutMinutes) {
                return item;
            }
        }
        return DELAY_LEVEL_MINUTES[DELAY_LEVEL_MINUTES.length - 1];
    }
}
