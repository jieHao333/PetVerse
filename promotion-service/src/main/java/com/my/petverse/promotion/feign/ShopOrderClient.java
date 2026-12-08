package com.my.petverse.promotion.feign;

import com.my.petverse.common.result.Result;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 商城订单 Feign 客户端：秒杀限购命中时回查订单域的真实已购数量与未支付订单
 * <p>
 * 秒杀域只维护 Redis 侧的库存与限购计数，订单事实存放在 shop-service（每服务独立库），
 * 因此校准计数必须经内部接口回查，不允许跨库直连 shop_order
 */
@FeignClient(name = "shop-service")
public interface ShopOrderClient {

    /** 查询用户在活动商品上已购买数量（不含已取消订单，内部接口） */
    @GetMapping("/shop/order/internal/activity-purchased")
    Result<Integer> countActivityPurchased(@RequestParam("userId") Long userId,
                                           @RequestParam("activityId") Long activityId,
                                           @RequestParam("productId") Long productId);

    /** 查询用户在该活动商品上仍未支付的订单ID（内部接口），无则返回 null */
    @GetMapping("/shop/order/internal/pending-order-id")
    Result<Long> findPendingOrderId(@RequestParam("userId") Long userId,
                                    @RequestParam("activityId") Long activityId,
                                    @RequestParam("productId") Long productId);
}
