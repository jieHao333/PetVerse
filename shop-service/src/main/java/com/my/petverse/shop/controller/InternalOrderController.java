package com.my.petverse.shop.controller;

import com.my.petverse.common.result.Result;
import com.my.petverse.shop.service.OrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 订单内部接口控制器（服务间调用，不经网关对外暴露）：
 * 供 promotion-service 在秒杀限购命中时回查订单域的真实已购情况，
 * 用于校准 Redis 限购计数与生成「有未支付订单」的差异化提示
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/shop/order/internal")
public class InternalOrderController {

    private final OrderService orderService;

    /** 查询用户在某活动商品上已购买数量（不含已取消订单） */
    @GetMapping("/activity-purchased")
    public Result<Integer> countActivityPurchased(@RequestParam("userId") Long userId,
                                                  @RequestParam("activityId") Long activityId,
                                                  @RequestParam("productId") Long productId) {
        return Result.success(orderService.countActivityPurchased(userId, activityId, productId));
    }

    /** 查询用户在该活动商品上仍未支付的订单ID，无则返回 null */
    @GetMapping("/pending-order-id")
    public Result<Long> findPendingOrderId(@RequestParam("userId") Long userId,
                                           @RequestParam("activityId") Long activityId,
                                           @RequestParam("productId") Long productId) {
        return Result.success(orderService.findPendingOrderId(userId, activityId, productId));
    }
}
