package com.my.petverse.shop.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.my.petverse.common.dto.shop.OrderActivityPreviewDTO;
import com.my.petverse.common.dto.shop.OrderBuyNowDTO;
import com.my.petverse.common.dto.shop.OrderCreateDTO;
import com.my.petverse.common.dto.shop.OrderPageQueryDTO;
import com.my.petverse.common.entity.shop.ShopOrder;
import com.my.petverse.common.result.PageResult;
import com.my.petverse.common.vo.shop.OrderActivityPreviewVO;
import com.my.petverse.common.vo.shop.OrderVO;

/**
 * 订单服务接口（目前仅支持到店自取，预留外卖配送扩展）
 */
public interface OrderService extends IService<ShopOrder> {

    /**
     * 从购物车勾选商品创建订单（同一店铺，扣减库存，生成待支付订单）
     *
     * @param userId 买家用户ID
     * @param dto    下单参数
     * @return 订单信息（待支付）
     */
    OrderVO createOrder(Long userId, OrderCreateDTO dto);

    /**
     * 直接购买下单（商品详情页立即购买，不经过购物车，扣减库存，生成待支付订单）
     *
     * @param userId 买家用户ID
     * @param dto    下单参数
     * @return 订单信息（待支付）
     */
    OrderVO buyNow(Long userId, OrderBuyNowDTO dto);

    /**
     * 支付订单（模拟支付，成功后生成取货码，订单进入待取货状态）
     *
     * @param userId  买家用户ID
     * @param orderId 订单ID
     * @return 支付后的订单信息
     */
    OrderVO payOrder(Long userId, Long orderId);

    /**
     * 取消订单（仅待支付订单可取消，回补库存）
     *
     * @param userId  买家用户ID
     * @param orderId 订单ID
     * @return 是否成功
     */
    boolean cancelOrder(Long userId, Long orderId);

    /**
     * 超时自动取消（由延迟消息消费者调用）：仅待支付订单会被取消并回补库存，
     * 已支付/已取消/已核销订单一律跳过，天然幂等，可安全重复消费
     *
     * @param orderId 订单ID
     * @return 是否执行了取消（非待支付状态返回 false）
     */
    boolean timeoutCancelOrder(Long orderId);

    /**
     * 分页查询我的订单（买家端）
     *
     * @param userId 买家用户ID
     * @param dto    查询参数
     * @return 订单分页
     */
    PageResult<OrderVO> pageMine(Long userId, OrderPageQueryDTO dto);

    /**
     * 查询订单详情（仅买家本人可见）
     *
     * @param userId  买家用户ID
     * @param orderId 订单ID
     * @return 订单信息
     */
    OrderVO getMyOrder(Long userId, Long orderId);

    /**
     * 分页查询店铺订单（商家端）
     *
     * @param userId 店主用户ID
     * @param dto    查询参数
     * @return 订单分页
     */
    PageResult<OrderVO> pageMerchant(Long userId, OrderPageQueryDTO dto);

    /**
     * 到店核销完成订单（商家端，买家凭取货码到店取货）
     *
     * @param userId     店主用户ID
     * @param orderId    订单ID
     * @param pickupCode 买家出示的取货码
     * @return 核销后的订单信息
     */
    OrderVO completeOrder(Long userId, Long orderId, String pickupCode);

    /**
     * 统计买家在某活动中已购买指定商品的数量（不含已取消订单）
     * <p>
     * 商品详情页据此展示「还可购买 N 件」并把数量上限收缩到剩余额度，
     * 真正的拦截仍在打造订单时进行，这里只是提前告知
     *
     * @param userId     买家用户ID
     * @param activityId 活动ID
     * @param productId  商品ID
     * @return 已购数量
     */
    Integer countActivityPurchased(Long userId, Long activityId, Long productId);

    /**
     * 查询用户在某活动商品上仍未支付的订单ID
     * <p>
     * 秒杀重复参与时用于给出可操作提示：有未支付订单就引导去支付/取消，
     * 没有才按限购拒绝
     *
     * @param userId     买家用户ID
     * @param activityId 活动ID
     * @param productId  商品ID
     * @return 待支付订单ID，无则返回 null
     */
    Long findPendingOrderId(Long userId, Long activityId, Long productId);

    /**
     * 活动优惠试算（只算价，不落单、不扣库存）
     * <p>
     * 与下单共用同一套试算逻辑，保证「确认订单」里看到的金额与实际成单一致；
     * 满减活动在这里给出阶梯抵扣金额，限时折扣/秒杀的优惠已体现在单价里
     *
     * @param dto 活动ID + 商品行（同一活动内）
     * @return 商品金额、活动优惠、应付金额与规则说明
     */
    OrderActivityPreviewVO previewActivity(OrderActivityPreviewDTO dto);
}
