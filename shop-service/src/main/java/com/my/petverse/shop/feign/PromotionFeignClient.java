package com.my.petverse.shop.feign;

import com.my.petverse.common.dto.promotion.ActivityDiscountDTO;
import com.my.petverse.common.dto.promotion.ActivityDiscountQueryDTO;
import com.my.petverse.common.dto.promotion.ActivityOrderUniqueDTO;
import com.my.petverse.common.dto.promotion.CouponDiscountDTO;
import com.my.petverse.common.dto.promotion.MerchantActivityJoinDTO;
import com.my.petverse.common.dto.promotion.OrderCouponDTO;
import com.my.petverse.common.entity.promotion.ActivityItem;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.vo.promotion.MerchantActivityItemVO;
import com.my.petverse.common.vo.promotion.MerchantActivityVO;
import com.my.petverse.common.vo.promotion.ProductActivityVO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/**
 * 促销服务 Feign 客户端：下单时按所选优惠券试算抵扣金额并核销，取消订单时退还优惠券；
 * 活动优惠试算与活动库存扣减/回补同样经此调用（活动库存由 promotion-service 独占写入）
 */
@FeignClient(name = "promotion-service")
public interface PromotionFeignClient {

    /** 按券方案计算订单优惠明细（内部接口，网关拦截外部 /internal/ 访问） */
    @PostMapping("/promotion/internal/user-coupons/discount")
    Result<CouponDiscountDTO> queryDiscountDetail(OrderCouponDTO orderCouponDTO);

    /** 核销指定优惠券（订单创建后调用，内部接口） */
    @PutMapping("/promotion/internal/user-coupons/use")
    Result<Void> writeOffCoupon(@RequestParam("couponIds") List<Long> userCouponIds);

    /** 退还指定优惠券（订单取消后调用，内部接口） */
    @PutMapping("/promotion/internal/user-coupons/refund")
    Result<Void> refundCoupon(@RequestParam("couponIds") List<Long> userCouponIds);

    /** 活动优惠试算：返回各商品活动单价与满减优惠金额（内部接口） */
    @PostMapping("/promotion/internal/activities/discount")
    Result<ActivityDiscountDTO> queryActivityDiscount(ActivityDiscountQueryDTO query);

    /** 查询活动的全部活动商品（内部接口） */
    @GetMapping("/promotion/internal/activities/items")
    Result<List<ActivityItem>> listActivityItems(@RequestParam("activityId") Long activityId);

    /**
     * 批量查询商品当前生效的活动（内部接口）
     * <p>
     * 商品列表与购物车需要把活动价随商品一并返回，活动数据只能经内部接口读取
     */
    @PostMapping("/promotion/internal/activities/products")
    Result<List<ProductActivityVO>> listProductActivities(@RequestBody List<Long> productIds);

    /** 条件扣减活动库存（内部接口），返回 false 表示库存不足 */
    @PutMapping("/promotion/internal/activities/items/deduct")
    Result<Boolean> deductActivityStock(@RequestParam("activityItemId") Long activityItemId,
                                        @RequestParam("quantity") int quantity);

    /** 回补活动库存（内部接口） */
    @PutMapping("/promotion/internal/activities/items/restore")
    Result<Void> restoreActivityStock(@RequestParam("activityItemId") Long activityItemId,
                                      @RequestParam("quantity") int quantity);

    /** 抢占秒杀下单幂等记录（内部接口）：首次返回 true，重复投递返回 false */
    @PostMapping("/promotion/internal/activities/order-unique")
    Result<Boolean> tryAcquireOrderUnique(@RequestBody ActivityOrderUniqueDTO dto);

    /** 查询已存在的幂等记录（内部接口），用于重复投递时取回订单 id */
    @GetMapping("/promotion/internal/activities/order-unique")
    Result<ActivityOrderUniqueDTO> queryOrderUnique(@RequestParam("activityId") Long activityId,
                                                    @RequestParam("userId") Long userId,
                                                    @RequestParam("productId") Long productId);

    /** 回填幂等记录的订单 id（内部接口） */
    @PutMapping("/promotion/internal/activities/order-unique/order-id")
    Result<Void> fillOrderId(@RequestParam("activityId") Long activityId,
                             @RequestParam("userId") Long userId,
                             @RequestParam("productId") Long productId,
                             @RequestParam("orderId") Long orderId);

    /** 释放秒杀幂等记录（内部接口）：订单取消/超时后调用，让用户能重新参与秒杀 */
    @DeleteMapping("/promotion/internal/activities/order-unique")
    Result<Void> releaseOrderUnique(@RequestParam("activityId") Long activityId,
                                    @RequestParam("userId") Long userId,
                                    @RequestParam("productId") Long productId);

    /** 写入秒杀结果（内部接口），供前端轮询 */
    @PutMapping("/promotion/internal/activities/seckill/result")
    Result<Void> markSeckillResult(@RequestParam("token") String token,
                                   @RequestParam("userId") Long userId,
                                   @RequestParam("status") int status,
                                   @RequestParam(value = "orderId", required = false) Long orderId,
                                   @RequestParam(value = "message", required = false) String message);

    /** 可报名的活动列表（内部接口），商家身份由本服务校验后只传 merchantId */
    @GetMapping("/promotion/internal/merchant-activities/available")
    Result<List<MerchantActivityVO>> listMerchantAvailableActivities(@RequestParam("merchantId") Long merchantId);

    /** 本店报名的活动商品明细（内部接口），商品名称/主图由本服务回填 */
    @GetMapping("/promotion/internal/merchant-activities/items")
    Result<List<MerchantActivityItemVO>> listMerchantActivityItems(@RequestParam("merchantId") Long merchantId,
                                                                  @RequestParam(value = "activityId", required = false)
                                                                  Long activityId);

    /** 报名活动商品（内部接口）：活动域写库后立即预热秒杀库存 */
    @PostMapping("/promotion/internal/merchant-activities/items")
    Result<MerchantActivityItemVO> joinMerchantActivity(@RequestBody MerchantActivityJoinDTO dto);

    /** 修改已报名的活动商品（内部接口）：秒杀活动同步 Redis 库存 */
    @PutMapping("/promotion/internal/merchant-activities/items/{itemId}")
    Result<MerchantActivityItemVO> updateMerchantActivityItem(@PathVariable("itemId") Long itemId,
                                                             @RequestBody MerchantActivityJoinDTO dto);

    /** 退出活动（内部接口）：删除报名记录并清理 Redis 活动库存 */
    @DeleteMapping("/promotion/internal/merchant-activities/items/{itemId}")
    Result<Void> quitMerchantActivity(@PathVariable("itemId") Long itemId,
                                      @RequestParam("merchantId") Long merchantId);
}
