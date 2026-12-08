package com.my.petverse.shop.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.my.petverse.common.dto.promotion.ActivityDiscountDTO;
import com.my.petverse.common.dto.promotion.ActivityDiscountQueryDTO;
import com.my.petverse.common.dto.promotion.ActivityOrderUniqueDTO;
import com.my.petverse.common.dto.promotion.CouponDiscountDTO;
import com.my.petverse.common.dto.promotion.OrderCouponDTO;
import com.my.petverse.common.dto.promotion.OrderProductDTO;
import com.my.petverse.common.dto.shop.OrderActivityPreviewDTO;
import com.my.petverse.common.dto.shop.OrderBuyNowDTO;
import com.my.petverse.common.dto.shop.OrderCreateDTO;
import com.my.petverse.common.dto.shop.OrderPageQueryDTO;
import com.my.petverse.common.entity.promotion.ActivityItem;
import com.my.petverse.common.entity.shop.CartItem;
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
import com.my.petverse.common.mq.message.SeckillReleaseMessage;
import com.my.petverse.common.result.PageResult;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.result.ResultCode;
import com.my.petverse.common.vo.shop.OrderActivityPreviewVO;
import com.my.petverse.common.vo.shop.OrderItemVO;
import com.my.petverse.common.vo.shop.OrderVO;
import com.my.petverse.shop.feign.PromotionFeignClient;
import com.my.petverse.shop.mapper.CartItemMapper;
import com.my.petverse.shop.mapper.MerchantMapper;
import com.my.petverse.shop.mapper.ProductMapper;
import com.my.petverse.shop.mapper.ShopOrderItemMapper;
import com.my.petverse.shop.mapper.ShopOrderMapper;
import com.my.petverse.shop.service.MerchantService;
import com.my.petverse.shop.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.seata.spring.annotation.GlobalTransactional;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 订单服务实现类（目前仅支持到店自取，预留外卖配送扩展）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderServiceImpl extends ServiceImpl<ShopOrderMapper, ShopOrder> implements OrderService {

    private final CartItemMapper cartItemMapper;

    private final ProductMapper productMapper;

    private final MerchantMapper merchantMapper;

    private final ShopOrderItemMapper orderItemMapper;

    private final MerchantService merchantService;

    private final MqEventPublisher mqEventPublisher;

    private final PromotionFeignClient promotionFeignClient;

    /** 元与分的换算倍数（promotion-service 优惠金额以分为单位） */
    private static final BigDecimal CENT_RATE = BigDecimal.valueOf(100);

    /** 支付超时时长（分钟），默认 10 分钟；超出延迟档位支持范围时向上取最近档位 */
    @Value("${petverse.order.pay-timeout-minutes:10}")
    private int payTimeoutMinutes;

    /** 秒杀订单支付超时时长（分钟），默认 10 分钟；到期未支付自动取消并回补活动库存 */
    @Value("${petverse.seckill.pay-timeout-minutes:10}")
    private int seckillPayTimeoutMinutes;

    /** 延迟消息档位 → 分钟数映射（档位 5~18 为固定档位，与 RabbitMQ 延迟队列的 TTL 一一对应） */
    private static final int[][] DELAY_LEVEL_MINUTES = {
            {5, 1}, {6, 2}, {7, 3}, {8, 4}, {9, 5}, {10, 6}, {11, 7},
            {12, 8}, {13, 9}, {14, 10}, {15, 20}, {16, 30}, {17, 60}, {18, 120}
    };

    /**
     * 将配置的支付超时分钟数解析为延迟档位与实际分钟数：
     * 取分钟数 ≥ 配置值的第一个档位（保持与原实现一致的档位取整行为）；
     * 前端倒计时与实际自动取消均以档位真实分钟数为准，保证两者一致
     */
    private int[] resolvePayTimeoutDelay() {
        return resolveDelayFor(payTimeoutMinutes);
    }

    /** 秒杀订单支付超时：独立配置（默认 10 分钟），加速库存周转 */
    private int[] resolveSeckillPayTimeoutDelay() {
        return resolveDelayFor(seckillPayTimeoutMinutes);
    }

    /** 按订单类型取支付超时档位：秒杀订单用秒杀配置，常规订单用常规配置 */
    private int[] resolvePayTimeoutDelay(ShopOrder order) {
        return order != null && Objects.equals(order.getOrderType(), OrderType.SECKILL.getValue())
                ? resolveSeckillPayTimeoutDelay() : resolvePayTimeoutDelay();
    }

    /** 按分钟数取最近的延迟档位（分钟数 ≥ 配置值的第一个档位） */
    private int[] resolveDelayFor(int minutes) {
        for (int[] item : DELAY_LEVEL_MINUTES) {
            if (item[1] >= minutes) {
                return item;
            }
        }
        return DELAY_LEVEL_MINUTES[DELAY_LEVEL_MINUTES.length - 1];
    }

    /** 订单号时间前缀格式 */
    private static final DateTimeFormatter ORDER_NO_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private static final SecureRandom RANDOM = new SecureRandom();

    @Override
    @GlobalTransactional(name = "petverse:order:create", rollbackFor = Exception.class)
    @Transactional(rollbackFor = Exception.class)
    public OrderVO createOrder(Long userId, OrderCreateDTO dto) {
        // 请求内的重复条目先去重，避免同一购物车条目被重复扣减库存
        List<Long> cartItemIds = dto.getCartItemIds().stream().distinct().collect(Collectors.toList());
        // 校验购物车条目归属，防止越权结算他人购物车
        List<CartItem> cartItems = cartItemMapper.selectBatchIds(cartItemIds).stream()
                .filter(item -> Objects.equals(item.getUserId(), userId))
                .collect(Collectors.toList());
        if (cartItems.size() != cartItemIds.size()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "部分购物车条目不存在，请刷新后重试");
        }
        // 校验商品有效性
        Set<Long> productIds = cartItems.stream().map(CartItem::getProductId).collect(Collectors.toSet());
        Map<Long, Product> products = productMapper.selectBatchIds(productIds).stream()
                .collect(Collectors.toMap(Product::getId, p -> p));
        for (CartItem item : cartItems) {
            Product product = products.get(item.getProductId());
            if (product == null || product.getStatus() == null || product.getStatus() != 1) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "商品已下架或不存在，请移除后重新结算");
            }
        }
        // 到店自取需到对应店铺取货，一次只能结算同一店铺的商品
        Set<Long> merchantIds = products.values().stream()
                .map(Product::getMerchantId)
                .collect(Collectors.toSet());
        if (merchantIds.size() > 1) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "一次只能结算同一店铺的商品，请分开下单");
        }
        Long merchantId = merchantIds.iterator().next();
        // 封禁/打烊/撤销冷静期的店铺不允许下单
        Merchant merchant = requireSellableMerchant(merchantId);
        // 购物车条目转购买清单后走统一下单流程
        List<long[]> buyItems = new ArrayList<>();
        for (CartItem item : cartItems) {
            buyItems.add(new long[]{item.getProductId(), item.getQuantity()});
        }
        OrderVO vo = buildOrder(userId, merchant, products, buyItems, dto.getRemark(), dto.getUserCouponId(),
                dto.getActivityId());
        // 已结算条目移出购物车（物理删除，释放 (user_id, product_id) 唯一索引）
        cartItemMapper.physicalDeleteBatch(userId, cartItemIds);
        return vo;
    }

    @Override
    @GlobalTransactional(name = "petverse:order:buy-now", rollbackFor = Exception.class)
    @Transactional(rollbackFor = Exception.class)
    public OrderVO buyNow(Long userId, OrderBuyNowDTO dto) {
        // 校验商品有效性与店铺营业状态（与购物车结算同一套规则）
        Product product = productMapper.selectById(dto.getProductId());
        if (product == null || product.getStatus() == null || product.getStatus() != 1) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "商品已下架或不存在，无法购买");
        }
        Merchant merchant = requireSellableMerchant(product.getMerchantId());
        // 直接购买不经过购物车，单商品成单
        return buildOrder(userId, merchant, Map.of(product.getId(), product),
                List.of(new long[]{product.getId(), dto.getQuantity()}), dto.getRemark(), dto.getUserCouponId(),
                dto.getActivityId());
    }

    /** 校验店铺当前可售并返回店铺实体，封禁/打烊/撤销冷静期统一在此拦截 */
    private Merchant requireSellableMerchant(Long merchantId) {
        Merchant merchant = merchantMapper.selectById(merchantId);
        if (merchant == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "店铺不存在，无法下单");
        }
        if (merchant.isBanned()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "该商家已被封禁，无法下单");
        }
        if (merchant.isWithdrawing()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "店铺已停止营业，无法下单");
        }
        if (merchant.getStatus() == null || merchant.getStatus() != 1) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "店铺已打烊，暂不营业");
        }
        return merchant;
    }

    /**
     * 统一下单流程（购物车结算与直接购买共用）：
     * 合并购买行并按商品ID升序扣减库存 → 活动优惠试算（活动价/满减）→ 优惠券试算抵扣 →
     * 生成待支付订单与商品快照明细 → 核销优惠券 → 事务提交后发送支付超时延迟消息
     *
     * @param buyItems     购买清单，每项为 {商品ID, 数量}，同一商品的多行会先合并
     * @param userCouponId 下单使用的用户优惠券ID，null 表示不使用优惠券
     * @param activityId   参与的活动ID，null 表示普通订单
     */
    private OrderVO buildOrder(Long userId, Merchant merchant, Map<Long, Product> products,
                               List<long[]> buyItems, String remark, Long userCouponId, Long activityId) {
        // 合并同一商品的购买行并用有序表按商品ID升序迭代：并发下单时各事务以相同顺序持有行锁，避免互相等待
        Map<Long, Integer> mergedItems = new TreeMap<>();
        for (long[] buyItem : buyItems) {
            mergedItems.merge(buyItem[0], (int) buyItem[1], Integer::sum);
        }
        // 活动优惠试算：活动价映射 + 满减优惠金额（无活动时返回 null）
        ActivityDiscountDTO activityDiscount = activityId == null
                ? null : queryActivityDiscount(activityId, products, mergedItems);
        // 各商品成交单价：参与活动取活动价，否则取商品售价
        Map<Long, BigDecimal> unitPriceMap = new HashMap<>();
        for (Map.Entry<Long, Integer> entry : mergedItems.entrySet()) {
            Product product = products.get(entry.getKey());
            BigDecimal activityPrice = activityDiscount == null
                    ? null : activityDiscount.getActivityPriceMap().get(entry.getKey());
            unitPriceMap.put(entry.getKey(), activityPrice != null ? activityPrice : product.getPrice());
        }
        // 活动商品配置：查一次，既用于每人限购校验，也用于后续活动库存扣减
        List<ActivityItem> activityItems = activityDiscount == null
                ? List.of() : queryActivityItems(activityId, mergedItems.keySet());
        // 每人限购校验必须在扣库存之前：单笔数量与累计已购都不能超过 limitPerUser
        validateActivityPurchaseLimit(userId, activityId, activityItems, mergedItems);
        // 原子扣减商品库存（stock >= quantity 才更新），并发下防止超卖
        for (Map.Entry<Long, Integer> entry : mergedItems.entrySet()) {
            Product product = products.get(entry.getKey());
            int quantity = entry.getValue();
            int updated = productMapper.update(null, new LambdaUpdateWrapper<Product>()
                    .eq(Product::getId, product.getId())
                    .ge(Product::getStock, quantity)
                    .setSql("stock = stock - {0}", quantity));
            if (updated == 0) {
                throw new BusinessException(ResultCode.BAD_REQUEST,
                        "商品「" + product.getName() + "」库存不足，请调整数量");
            }
        }
        // 活动库存由 promotion-service 独占写入，条件扣减防超卖（DB 兜底）
        if (activityDiscount != null) {
            deductActivityStockQuietly(activityId, activityItems, mergedItems);
        }
        // 生成待支付订单与商品快照明细
        ShopOrder order = new ShopOrder();
        order.setOrderNo(generateOrderNo());
        order.setUserId(userId);
        order.setMerchantId(merchant.getId());
        order.setStatus(OrderStatus.PENDING_PAYMENT.getCode());
        order.setPickupType(PickupType.SELF_PICKUP.getCode());
        order.setOrderType(activityDiscount == null
                ? OrderType.NORMAL.getValue() : OrderType.ACTIVITY.getValue());
        order.setActivityId(activityId);
        order.setRemark(remark);
        BigDecimal totalAmount = BigDecimal.ZERO;
        for (Map.Entry<Long, Integer> entry : mergedItems.entrySet()) {
            BigDecimal unitPrice = unitPriceMap.get(entry.getKey());
            totalAmount = totalAmount.add(unitPrice.multiply(BigDecimal.valueOf(entry.getValue())));
        }
        // 优惠叠加规则：活动不可叠加券时取更优者；可叠加时券按活动价后金额计算
        BigDecimal activityDiscountAmount = activityDiscount == null || activityDiscount.getDiscountAmount() == null
                ? BigDecimal.ZERO : BigDecimal.valueOf(activityDiscount.getDiscountAmount(), 2);
        BigDecimal couponDiscount = BigDecimal.ZERO;
        if (userCouponId != null) {
            boolean canJoin = activityDiscount != null && Boolean.TRUE.equals(activityDiscount.getJoinCoupon());
            if (activityDiscount == null || canJoin) {
                couponDiscount = queryCouponDiscount(userId, userCouponId, products, mergedItems, unitPriceMap,
                        totalAmount);
            } else {
                // 互斥：比较两者优惠金额，取更优者
                BigDecimal candidate = queryCouponDiscount(userId, userCouponId, products, mergedItems,
                        unitPriceMap, totalAmount);
                if (candidate.compareTo(activityDiscountAmount) > 0) {
                    couponDiscount = candidate;
                    activityDiscountAmount = BigDecimal.ZERO;
                } else {
                    userCouponId = null;
                }
            }
        }
        BigDecimal discountAmount = activityDiscountAmount.add(couponDiscount);
        order.setTotalAmount(totalAmount);
        order.setDiscountAmount(discountAmount);
        order.setPayAmount(totalAmount.subtract(discountAmount));
        order.setUserCouponId(userCouponId);
        save(order);
        for (Map.Entry<Long, Integer> entry : mergedItems.entrySet()) {
            Product product = products.get(entry.getKey());
            BigDecimal unitPrice = unitPriceMap.get(entry.getKey());
            ShopOrderItem orderItem = new ShopOrderItem();
            orderItem.setOrderId(order.getId());
            orderItem.setProductId(product.getId());
            orderItem.setProductName(product.getName());
            orderItem.setProductImage(product.getImageUrl());
            orderItem.setPrice(unitPrice);
            orderItem.setQuantity(entry.getValue());
            orderItem.setAmount(unitPrice.multiply(BigDecimal.valueOf(entry.getValue())));
            orderItemMapper.insert(orderItem);
        }
        // 核销优惠券：放在订单与明细落库之后，核销失败抛异常使本地事务回滚，
        // 订单不会带着未核销的优惠金额创建成功
        if (userCouponId != null) {
            Result<Void> writeOff = promotionFeignClient.writeOffCoupon(List.of(userCouponId));
            if (writeOff == null || writeOff.getCode() != ResultCode.SUCCESS.getCode()) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "优惠券核销失败，请稍后重试");
            }
        }
        // 事务提交后发送超时延迟消息，到期后若仍未支付由消费者自动取消并回补库存，防止库存被永久占用；
        // 消费端按订单状态幂等处理，消息重复投递或下单后已支付/取消均安全（发送失败仅记日志，不影响下单）
        int[] delay = resolvePayTimeoutDelay();
        mqEventPublisher.publishDelayedAfterCommit(MqTopics.ORDER_TIMEOUT, MqTopics.TAG_ORDER_TIMEOUT,
                new OrderTimeoutMessage(order.getId()), "order-timeout:" + order.getId(),
                delay[0]);
        return toVO(order, merchant.getShopName(), listItems(order.getId()));
    }

    /**
     * 活动优惠试算：向 promotion-service 查询各商品活动单价与满减优惠金额
     *
     * @return 活动优惠信息，活动服务不可用或活动不可用时抛业务异常拒绝下单
     */
    private ActivityDiscountDTO queryActivityDiscount(Long activityId, Map<Long, Product> products,
                                                      Map<Long, Integer> mergedItems) {
        List<OrderProductDTO> orderProducts = mergedItems.entrySet().stream()
                .map(entry -> {
                    Product product = products.get(entry.getKey());
                    return new OrderProductDTO()
                            .setId(product.getId())
                            .setCategoryId(product.getCategory() == null ? null : product.getCategory().longValue())
                            .setPrice(product.getPrice().multiply(BigDecimal.valueOf(entry.getValue()))
                                    .multiply(CENT_RATE).intValue());
                })
                .collect(Collectors.toList());
        ActivityDiscountQueryDTO query = new ActivityDiscountQueryDTO()
                .setActivityId(activityId)
                .setProductList(orderProducts);
        ActivityDiscountDTO discount;
        try {
            Result<ActivityDiscountDTO> result = promotionFeignClient.queryActivityDiscount(query);
            discount = result == null ? null : result.getData();
        } catch (Exception e) {
            log.error("活动优惠试算失败，activityId={}", activityId, e);
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动服务不可用，请稍后重试");
        }
        if (discount == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动不可用，请刷新后重试");
        }
        return discount;
    }

    /**
     * 扣减活动库存：活动库存由 promotion-service 独占写入（守住每服务独立库约定），
     * 这里通过内部接口条件扣减；失败时抛异常使本地事务回滚
     */
    private void deductActivityStockQuietly(Long activityId, List<ActivityItem> activityItems,
                                            Map<Long, Integer> mergedItems) {
        if (activityItems.isEmpty()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "所选商品不在活动范围内，请重新选择");
        }
        // 按商品ID升序扣减，与其他事务保持同一加锁顺序
        Map<Long, ActivityItem> itemMap = activityItems.stream()
                .collect(Collectors.toMap(ActivityItem::getProductId, i -> i, (a, b) -> a));
        for (Map.Entry<Long, Integer> entry : new TreeMap<>(mergedItems).entrySet()) {
            ActivityItem item = itemMap.get(entry.getKey());
            if (item == null) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "所选商品不在活动范围内，请重新选择");
            }
            Result<Boolean> result;
            try {
                result = promotionFeignClient.deductActivityStock(item.getId(), entry.getValue());
            } catch (Exception e) {
                log.error("活动库存扣减失败，activityItemId={}", item.getId(), e);
                throw new BusinessException(ResultCode.BAD_REQUEST, "活动服务不可用，请稍后重试");
            }
            if (result == null || !Boolean.TRUE.equals(result.getData())) {
                throw new BusinessException(ResultCode.SOLD_OUT, "活动商品库存不足，请调整数量");
            }
        }
    }

    /**
     * 常规活动（限时折扣 / 满减）每人限购校验
     * <p>
     * 秒杀靠 Redis 预扣 + 活动幂等记录保证每人一单，常规活动没有这层约束，
     * 必须在落单前按「单笔数量」与「累计已购（不含已取消订单）」双重校验，
     * 否则同一用户可以换着批次反复下单把活动库存买空
     */
    private void validateActivityPurchaseLimit(Long userId, Long activityId,
                                              List<ActivityItem> activityItems,
                                              Map<Long, Integer> mergedItems) {
        if (activityId == null || activityItems.isEmpty()) {
            return;
        }
        Map<Long, ActivityItem> itemMap = activityItems.stream()
                .collect(Collectors.toMap(ActivityItem::getProductId, i -> i, (a, b) -> a));
        for (Map.Entry<Long, Integer> entry : mergedItems.entrySet()) {
            ActivityItem item = itemMap.get(entry.getKey());
            // 不在活动范围内由库存扣减环节统一报错，此处只处理有限购配置的商品
            if (item == null || item.getLimitPerUser() == null || item.getLimitPerUser() <= 0) {
                continue;
            }
            int limit = item.getLimitPerUser();
            int quantity = entry.getValue();
            Integer purchased = orderItemMapper.sumActivityPurchasedQuantity(
                    userId, activityId, entry.getKey(), OrderStatus.CANCELLED.getCode());
            int bought = purchased == null ? 0 : purchased;
            if (bought + quantity > limit) {
                throw new BusinessException(ResultCode.BAD_REQUEST,
                        "该活动商品每人限购 " + limit + " 件"
                                + (bought > 0 ? "，你已购买 " + bought + " 件" : "，请调整数量"));
            }
        }
    }

    /** 查询活动商品列表（内部接口） */
    private List<ActivityItem> queryActivityItems(Long activityId, Set<Long> productIds) {
        try {
            Result<List<ActivityItem>> result = promotionFeignClient.listActivityItems(activityId);
            if (result == null || result.getData() == null) {
                return List.of();
            }
            return result.getData().stream()
                    .filter(i -> productIds.contains(i.getProductId()))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("查询活动商品失败，activityId={}", activityId, e);
            throw new BusinessException(ResultCode.BAD_REQUEST, "活动服务不可用，请稍后重试");
        }
    }

    /**
     * 调用 promotion-service 试算所选优惠券在当前商品组合下的抵扣金额：
     * 组装商品 id/分类/小计（分）交给优惠方案计算服务校验门槛与计算明细，
     * 券不可用（无方案或优惠金额非正数）时拒绝下单
     */
    private BigDecimal queryCouponDiscount(Long userId, Long userCouponId, Map<Long, Product> products,
                                           Map<Long, Integer> mergedItems, Map<Long, BigDecimal> unitPriceMap,
                                           BigDecimal totalAmount) {
        List<OrderProductDTO> orderProducts = mergedItems.entrySet().stream()
                .map(entry -> {
                    Product product = products.get(entry.getKey());
                    BigDecimal unitPrice = unitPriceMap.get(entry.getKey());
                    return new OrderProductDTO()
                            .setId(product.getId())
                            .setCategoryId(product.getCategory() == null ? null : product.getCategory().longValue())
                            .setPrice(unitPrice.multiply(BigDecimal.valueOf(mergedItems.get(product.getId())))
                                    .multiply(CENT_RATE).intValue());
                })
                .collect(Collectors.toList());
        OrderCouponDTO orderCoupon = new OrderCouponDTO();
        orderCoupon.setUserCouponIds(List.of(userCouponId));
        orderCoupon.setProductList(orderProducts);
        CouponDiscountDTO discount;
        try {
            Result<CouponDiscountDTO> result = promotionFeignClient.queryDiscountDetail(orderCoupon);
            discount = result == null ? null : result.getData();
        } catch (Exception e) {
            log.error("优惠券优惠金额试算失败，userCouponId={}", userCouponId, e);
            throw new BusinessException(ResultCode.BAD_REQUEST, "优惠券服务不可用，请稍后重试");
        }
        if (discount == null || discount.getDiscountAmount() == null || discount.getDiscountAmount() <= 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "优惠券不满足当前订单使用条件，请重新选择");
        }
        int discountCents = Math.min(discount.getDiscountAmount(),
                totalAmount.multiply(CENT_RATE).intValue());
        return BigDecimal.valueOf(discountCents, 2);
    }

    /** 取消订单时退还已使用的优惠券（promotion-service 不可用时仅记日志，不阻断取消流程） */
    private void refundCouponQuietly(ShopOrder order) {
        if (order.getUserCouponId() == null) {
            return;
        }
        try {
            promotionFeignClient.refundCoupon(List.of(order.getUserCouponId()));
        } catch (Exception e) {
            log.error("退还优惠券失败，orderId={}, userCouponId={}", order.getId(), order.getUserCouponId(), e);
        }
    }

    @Override
    public OrderVO payOrder(Long userId, Long orderId) {
        ShopOrder order = getOwnOrder(userId, orderId);
        // 支付超时：当场取消订单并拒绝支付（惰性取消），延迟消息延迟或丢失时超时订单也不会支付成功；
        // 支付成功后再次超时取消会被状态条件更新拦截（状态已非待支付），两者不会冲突
        if (Objects.equals(order.getStatus(), OrderStatus.PENDING_PAYMENT.getCode()) && isPayExpired(order)) {
            doCancelOrder(order);
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单支付已超时，已自动取消，请重新下单");
        }
        if (!Objects.equals(order.getStatus(), OrderStatus.PENDING_PAYMENT.getCode())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单不是待支付状态，无法支付");
        }
        // 商家被封禁后禁止继续完成支付，未支付订单会随支付超时自动取消并回补库存
        Merchant merchant = merchantMapper.selectById(order.getMerchantId());
        if (merchant == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "店铺不存在，订单无法支付");
        }
        if (merchant.isBanned()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "该商家已被封禁，订单无法支付");
        }
        // 模拟支付成功，生成取货码作为到店核销凭证；
        // 状态条件更新限制仅待支付可支付，与超时取消互斥，不会出现支付后又被取消
        int updated = baseMapper.update(null, new LambdaUpdateWrapper<ShopOrder>()
                .eq(ShopOrder::getId, order.getId())
                .eq(ShopOrder::getStatus, OrderStatus.PENDING_PAYMENT.getCode())
                .set(ShopOrder::getStatus, OrderStatus.PENDING_PICKUP.getCode())
                .set(ShopOrder::getPickupCode, generatePickupCode())
                .set(ShopOrder::getPayTime, LocalDateTime.now()));
        if (updated == 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单状态已变化，请刷新后重试");
        }
        return toVO(getById(orderId), loadShopName(order.getMerchantId()), listItems(orderId));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean cancelOrder(Long userId, Long orderId) {
        ShopOrder order = getOwnOrder(userId, orderId);
        if (!Objects.equals(order.getStatus(), OrderStatus.PENDING_PAYMENT.getCode())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "仅待支付订单可以取消");
        }
        if (!doCancelOrder(order)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单已被取消，请刷新后重试");
        }
        return true;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean timeoutCancelOrder(Long orderId) {
        ShopOrder order = getById(orderId);
        // 订单不存在或已非待支付状态（已支付/已取消/已核销）时直接跳过，重复消费安全；
        // 支付超时后由支付接口惰性取消的订单同样会被这里幂等跳过（状态条件更新双保险）
        if (order == null || !Objects.equals(order.getStatus(), OrderStatus.PENDING_PAYMENT.getCode())) {
            return false;
        }
        return doCancelOrder(order);
    }

    /**
     * 取消待支付订单并回补库存（用户主动取消、超时延迟消息、支付接口惰性取消共用）。
     * 状态变更为条件更新（仅待支付可改已取消），并发下只有一个调用者成功，
     * 成功者才回补库存，保证不重复回补；返回 false 表示订单已被其他路径处理
     */
    private boolean doCancelOrder(ShopOrder order) {
        int updated = baseMapper.update(null, new LambdaUpdateWrapper<ShopOrder>()
                .eq(ShopOrder::getId, order.getId())
                .eq(ShopOrder::getStatus, OrderStatus.PENDING_PAYMENT.getCode())
                .set(ShopOrder::getStatus, OrderStatus.CANCELLED.getCode())
                .set(ShopOrder::getCancelTime, LocalDateTime.now()));
        if (updated == 0) {
            return false;
        }
        // 回补扣减的库存（仅条件更新抢占成功的一方执行，不会重复回补）；
        // 按商品ID升序回补，与下单扣减保持同一加锁顺序
        List<ShopOrderItem> items = listOrderItems(order.getId());
        items.sort(Comparator.comparing(ShopOrderItem::getProductId));
        boolean seckillOrder = Objects.equals(order.getOrderType(), OrderType.SECKILL.getValue());
        for (ShopOrderItem item : items) {
            // 秒杀订单的活动库存由 promotion-service 持有并已通过 release 消息回补，不回补商品库存
            if (!seckillOrder) {
                productMapper.update(null, new LambdaUpdateWrapper<Product>()
                        .eq(Product::getId, item.getProductId())
                        .setSql("stock = stock + {0}", item.getQuantity()));
            }
        }
        // 回补活动库存（常规活动）与秒杀 Redis 预扣
        restoreActivityStockQuietly(order, items);
        // 退还下单时使用的优惠券（仅条件更新抢占成功的一方执行，不会重复退还）
        refundCouponQuietly(order);
        return true;
    }

    /**
     * 回补活动库存：
     * 常规活动（限时折扣/满减）与秒杀订单都通过内部接口回补 activity_item.stock；
     * 秒杀订单额外发 seckill-release 消息，由 promotion-service 归还 Redis 预扣库存与限购计数
     * （回补幂等由 release Lua 脚本按 token 的 SETNX 标记保证）。
     * 失败仅记日志，不阻断取消流程，交由对账任务发现偏差后人工校准
     */
    private void restoreActivityStockQuietly(ShopOrder order, List<ShopOrderItem> items) {
        if (order.getActivityId() == null || items.isEmpty()) {
            return;
        }
        boolean seckillOrder = Objects.equals(order.getOrderType(), OrderType.SECKILL.getValue());
        // 按明细查询活动商品，逐一对应回补（多商品活动需逐个回补，不能只存一个 activityItemId）
        Set<Long> productIds = items.stream().map(ShopOrderItem::getProductId).collect(Collectors.toSet());
        List<ActivityItem> activityItems;
        try {
            activityItems = queryActivityItems(order.getActivityId(), productIds);
        } catch (Exception e) {
            log.error("查询活动商品失败，跳过活动库存回补，orderId={}", order.getId(), e);
            return;
        }
        Map<Long, ActivityItem> itemMap = activityItems.stream()
                .collect(Collectors.toMap(ActivityItem::getProductId, i -> i, (a, b) -> a));
        for (ShopOrderItem item : items) {
            ActivityItem activityItem = itemMap.get(item.getProductId());
            if (activityItem == null) {
                log.error("未找到活动商品，跳过活动库存回补，orderId={}, productId={}",
                        order.getId(), item.getProductId());
                continue;
            }
            // 1.回补 DB 活动库存（常规活动与秒杀订单都需要）
            try {
                promotionFeignClient.restoreActivityStock(activityItem.getId(), item.getQuantity());
            } catch (Exception e) {
                log.error("回补活动库存失败，orderId={}, activityItemId={}",
                        order.getId(), activityItem.getId(), e);
            }
            // 2.秒杀订单额外归还 Redis 预扣库存与限购计数
            if (seckillOrder) {
                String token = querySeckillTokenQuietly(order, item.getProductId());
                if (token == null) {
                    log.info("秒杀订单无幂等记录（可能已释放），跳过 Redis 回补，orderId={}", order.getId());
                } else {
                    SeckillReleaseMessage release = new SeckillReleaseMessage(token, order.getUserId(),
                            order.getActivityId(), item.getProductId(), item.getQuantity(), order.getId(),
                            SeckillReleaseMessage.REASON_TIMEOUT);
                    mqEventPublisher.publish(MqTopics.SECKILL_RELEASE, MqTopics.TAG_SECKILL_RELEASE,
                            release, "seckill-release:" + token);
                }
                // 3.释放幂等记录：订单取消后限购额度已归还，用户应能重新参与秒杀；
                //    不释放的话再次落单会被唯一索引判为重复投递，直接返回这笔已取消的订单
                try {
                    promotionFeignClient.releaseOrderUnique(
                            order.getActivityId(), order.getUserId(), item.getProductId());
                } catch (Exception e) {
                    log.error("释放秒杀幂等记录失败，orderId={}, productId={}",
                            order.getId(), item.getProductId(), e);
                }
            }
        }
    }

    /** 查询秒杀订单的幂等令牌（Redis 回补幂等依赖该 token），失败返回 null */
    private String querySeckillTokenQuietly(ShopOrder order, Long productId) {
        try {
            Result<ActivityOrderUniqueDTO> result = promotionFeignClient.queryOrderUnique(
                    order.getActivityId(), order.getUserId(), productId);
            return result == null || result.getData() == null ? null : result.getData().getToken();
        } catch (Exception e) {
            log.error("查询秒杀幂等令牌失败，orderId={}", order.getId(), e);
            return null;
        }
    }

    /** 判断待支付订单是否已超过支付截止时间（下单时间 + 支付超时时长，按订单类型取配置） */
    private boolean isPayExpired(ShopOrder order) {
        if (order.getCreateTime() == null) {
            return false;
        }
        LocalDateTime deadline = order.getCreateTime().plusMinutes(resolvePayTimeoutDelay(order)[1]);
        return !LocalDateTime.now().isBefore(deadline);
    }

    @Override
    public PageResult<OrderVO> pageMine(Long userId, OrderPageQueryDTO dto) {
        Page<ShopOrder> page = page(new Page<>(dto.getPageNum(), dto.getPageSize()),
                new LambdaQueryWrapper<ShopOrder>()
                        .eq(ShopOrder::getUserId, userId)
                        .eq(dto.getStatus() != null, ShopOrder::getStatus, dto.getStatus())
                        .orderByDesc(ShopOrder::getCreateTime));
        return toPageResult(page);
    }

    @Override
    public OrderVO getMyOrder(Long userId, Long orderId) {
        ShopOrder order = getOwnOrder(userId, orderId);
        return toVO(order, loadShopName(order.getMerchantId()), listItems(order.getId()));
    }

    @Override
    public PageResult<OrderVO> pageMerchant(Long userId, OrderPageQueryDTO dto) {
        // 打烊与撤销冷静期仍可查看/处理历史订单，仅封禁店铺禁止操作
        Merchant merchant = merchantService.getManageMerchant(userId);
        Page<ShopOrder> page = page(new Page<>(dto.getPageNum(), dto.getPageSize()),
                new LambdaQueryWrapper<ShopOrder>()
                        .eq(ShopOrder::getMerchantId, merchant.getId())
                        .eq(dto.getStatus() != null, ShopOrder::getStatus, dto.getStatus())
                        .orderByDesc(ShopOrder::getCreateTime));
        return toPageResult(page);
    }

    @Override
    public OrderVO completeOrder(Long userId, Long orderId, String pickupCode) {
        // 打烊/撤销冷静期允许继续核销已产生的待取货订单
        Merchant merchant = merchantService.getManageMerchant(userId);
        ShopOrder order = getById(orderId);
        // 校验订单归属本店，防止越权核销他店订单
        if (order == null || !Objects.equals(order.getMerchantId(), merchant.getId())) {
            throw new BusinessException(ResultCode.NOT_FOUND, "订单不存在");
        }
        if (!Objects.equals(order.getStatus(), OrderStatus.PENDING_PICKUP.getCode())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "订单不是待取货状态，无法核销");
        }
        // 核对买家出示的取货码
        if (StringUtils.hasText(pickupCode) && !pickupCode.trim().equals(order.getPickupCode())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "取货码不正确");
        }
        order.setStatus(OrderStatus.COMPLETED.getCode());
        order.setFinishTime(LocalDateTime.now());
        updateById(order);
        return toVO(order, merchant.getShopName(), listItems(order.getId()));
    }

    @Override
    public Integer countActivityPurchased(Long userId, Long activityId, Long productId) {
        if (activityId == null || productId == null) {
            return 0;
        }
        Integer purchased = orderItemMapper.sumActivityPurchasedQuantity(
                userId, activityId, productId, OrderStatus.CANCELLED.getCode());
        return purchased == null ? 0 : purchased;
    }

    @Override
    public Long findPendingOrderId(Long userId, Long activityId, Long productId) {
        if (activityId == null || productId == null) {
            return null;
        }
        return orderItemMapper.findLatestOrderId(
                userId, activityId, productId, OrderStatus.PENDING_PAYMENT.getCode());
    }

    @Override
    public OrderActivityPreviewVO previewActivity(OrderActivityPreviewDTO dto) {
        Map<Long, Integer> mergedItems = new TreeMap<>();
        for (OrderActivityPreviewDTO.Item item : dto.getItems()) {
            mergedItems.merge(item.getProductId(), item.getQuantity(), Integer::sum);
        }
        Map<Long, Product> products = new HashMap<>();
        for (Product product : productMapper.selectBatchIds(mergedItems.keySet())) {
            if (product.getStatus() == null || product.getStatus() != 1) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "商品已下架或不存在，请刷新后重试");
            }
            products.put(product.getId(), product);
        }
        if (products.size() != mergedItems.size()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "商品已下架或不存在，请刷新后重试");
        }
        // 与下单复用同一套试算，保证预览金额和实际成单金额一致
        ActivityDiscountDTO discount = queryActivityDiscount(dto.getActivityId(), products, mergedItems);
        BigDecimal totalAmount = BigDecimal.ZERO;
        for (Map.Entry<Long, Integer> entry : mergedItems.entrySet()) {
            Product product = products.get(entry.getKey());
            BigDecimal activityPrice = discount.getActivityPriceMap().get(entry.getKey());
            BigDecimal unitPrice = activityPrice != null ? activityPrice : product.getPrice();
            totalAmount = totalAmount.add(unitPrice.multiply(BigDecimal.valueOf(entry.getValue())));
        }
        BigDecimal activityDiscount = discount.getDiscountAmount() == null
                ? BigDecimal.ZERO : BigDecimal.valueOf(discount.getDiscountAmount(), 2);
        OrderActivityPreviewVO vo = new OrderActivityPreviewVO();
        vo.setTotalAmount(totalAmount);
        vo.setActivityDiscountAmount(activityDiscount);
        vo.setPayAmount(totalAmount.subtract(activityDiscount));
        vo.setRule(discount.getRule());
        return vo;
    }

    /** 查询订单并校验归属，防止越权访问他人订单 */
    private ShopOrder getOwnOrder(Long userId, Long orderId) {
        ShopOrder order = getById(orderId);
        if (order == null || !Objects.equals(order.getUserId(), userId)) {
            throw new BusinessException(ResultCode.NOT_FOUND, "订单不存在");
        }
        return order;
    }

    /** 分页结果统一转换：批量加载明细与店铺名，避免循环查库 */
    private PageResult<OrderVO> toPageResult(Page<ShopOrder> page) {
        List<ShopOrder> orders = page.getRecords();
        if (orders.isEmpty()) {
            return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), List.of());
        }
        Set<Long> orderIds = orders.stream().map(ShopOrder::getId).collect(Collectors.toSet());
        Map<Long, List<OrderItemVO>> itemsMap = orderItemMapper.selectList(
                        new LambdaQueryWrapper<ShopOrderItem>().in(ShopOrderItem::getOrderId, orderIds)).stream()
                .collect(Collectors.groupingBy(ShopOrderItem::getOrderId,
                        Collectors.mapping(this::toItemVO, Collectors.toList())));
        Set<Long> merchantIds = orders.stream().map(ShopOrder::getMerchantId).collect(Collectors.toSet());
        Map<Long, String> shopNames = merchantMapper.selectBatchIds(merchantIds).stream()
                .collect(Collectors.toMap(Merchant::getId, Merchant::getShopName));
        List<OrderVO> vos = orders.stream()
                .map(order -> toVO(order, shopNames.get(order.getMerchantId()),
                        itemsMap.getOrDefault(order.getId(), List.of())))
                .collect(Collectors.toList());
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(), vos);
    }

    /** 查询订单明细实体列表 */
    private List<ShopOrderItem> listOrderItems(Long orderId) {
        return orderItemMapper.selectList(
                new LambdaQueryWrapper<ShopOrderItem>().eq(ShopOrderItem::getOrderId, orderId));
    }

    /** 查询订单明细 VO 列表 */
    private List<OrderItemVO> listItems(Long orderId) {
        return listOrderItems(orderId).stream().map(this::toItemVO).collect(Collectors.toList());
    }

    /** 查询店铺名称 */
    private String loadShopName(Long merchantId) {
        Merchant merchant = merchantMapper.selectById(merchantId);
        return merchant == null ? null : merchant.getShopName();
    }

    /** 订单号：时间戳 + 6位随机数字 */
    private String generateOrderNo() {
        return LocalDateTime.now().format(ORDER_NO_FORMAT) + String.format("%06d", RANDOM.nextInt(1000000));
    }

    /** 取货码：6位随机数字，到店核销凭证 */
    private String generatePickupCode() {
        return String.format("%06d", RANDOM.nextInt(1000000));
    }

    /** DO 转 VO，附加店铺名称、状态与取货方式名称、明细列表 */
    private OrderVO toVO(ShopOrder order, String shopName, List<OrderItemVO> items) {
        OrderVO vo = new OrderVO();
        BeanUtils.copyProperties(order, vo);
        vo.setShopName(shopName);
        OrderStatus status = OrderStatus.of(order.getStatus());
        vo.setStatusName(status == null ? null : status.getDesc());
        OrderType orderType = OrderType.of(order.getOrderType());
        vo.setOrderTypeName(orderType == null ? null : orderType.getDesc());
        PickupType pickupType = PickupType.of(order.getPickupType());
        vo.setPickupTypeName(pickupType == null ? null : pickupType.getDesc());
        // 待支付订单：已超时的当场惰性取消（回补库存）并按已取消返回，保证任何查询出口展示的状态与实际一致；
        // 未超时的返回支付截止时间，供前端倒计时展示（时长与实际延迟取消档位保持一致）
        if (status == OrderStatus.PENDING_PAYMENT && order.getCreateTime() != null) {
            if (isPayExpired(order)) {
                if (doCancelOrder(order)) {
                    vo.setStatus(OrderStatus.CANCELLED.getCode());
                    vo.setStatusName(OrderStatus.CANCELLED.getDesc());
                } else {
                    // 乐观锁未抢到（并发下已被其他路径取消或支付），回读真实状态展示，避免展示滞后
                    ShopOrder fresh = getById(order.getId());
                    OrderStatus actual = fresh == null ? null : OrderStatus.of(fresh.getStatus());
                    if (fresh != null) {
                        vo.setStatus(fresh.getStatus());
                        vo.setStatusName(actual == null ? null : actual.getDesc());
                    }
                }
            } else {
                vo.setPayDeadline(order.getCreateTime().plusMinutes(resolvePayTimeoutDelay(order)[1]));
            }
        }
        vo.setItems(items);
        return vo;
    }

    /** 明细 DO 转 VO */
    private OrderItemVO toItemVO(ShopOrderItem item) {
        OrderItemVO vo = new OrderItemVO();
        BeanUtils.copyProperties(item, vo);
        return vo;
    }
}
