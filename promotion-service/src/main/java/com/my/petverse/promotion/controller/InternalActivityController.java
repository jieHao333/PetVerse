package com.my.petverse.promotion.controller;

import com.my.petverse.common.dto.promotion.ActivityDiscountDTO;
import com.my.petverse.common.dto.promotion.ActivityDiscountQueryDTO;
import com.my.petverse.common.dto.promotion.ActivityOrderUniqueDTO;
import com.my.petverse.common.entity.promotion.ActivityItem;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.vo.promotion.ProductActivityVO;
import com.my.petverse.promotion.cache.SeckillStockCache;
import com.my.petverse.promotion.service.ActivityItemService;
import com.my.petverse.promotion.service.ActivityService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 营销活动内部接口控制器：供 shop-service 下单试算、扣减/回补活动库存调用。
 * 网关会拦截外部对 /internal/ 路径的访问，仅允许服务间调用
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/promotion/internal/activities")
public class InternalActivityController {

    private final ActivityService activityService;

    private final ActivityItemService activityItemService;

    private final SeckillStockCache seckillStockCache;

    /** 活动优惠试算：返回各商品活动单价与满减优惠金额 */
    @PostMapping("/discount")
    public Result<ActivityDiscountDTO> queryActivityDiscount(@RequestBody ActivityDiscountQueryDTO query) {
        return Result.success(activityService.queryActivityDiscount(query));
    }

    /** 查询活动的全部活动商品（shop-service 下单扣减活动库存前调用） */
    @GetMapping("/items")
    public Result<List<ActivityItem>> listActivityItems(@RequestParam("activityId") Long activityId) {
        return Result.success(activityItemService.listByActivityId(activityId));
    }

    /**
     * 批量查询商品当前生效的活动（shop-service 商品列表 / 购物车回填活动价时调用）
     * <p>
     * 活动库由 promotion-service 独占，商品侧不跨库直连 activity_item，只能走此内部接口
     */
    @PostMapping("/products")
    public Result<List<ProductActivityVO>> listProductActivities(@RequestBody List<Long> productIds) {
        return Result.success(activityService.queryProductActivities(productIds));
    }

    /**
     * 条件扣减活动库存（DB 防超卖兜底），供 shop-service 常规活动下单与秒杀落单调用
     *
     * @return true 表示扣减成功，false 表示库存不足
     */
    @PutMapping("/items/deduct")
    public Result<Boolean> deductStock(@RequestParam("activityItemId") Long activityItemId,
                                       @RequestParam("quantity") int quantity) {
        return Result.success(activityItemService.deductStock(activityItemId, quantity));
    }

    /** 回补活动库存（订单取消/超时/落单失败时调用） */
    @PutMapping("/items/restore")
    public Result<Void> restoreStock(@RequestParam("activityItemId") Long activityItemId,
                                     @RequestParam("quantity") int quantity) {
        activityItemService.restoreStock(activityItemId, quantity);
        return Result.success();
    }

    /**
     * 抢占秒杀下单幂等记录（shop-service 落单第一步调用）
     * <p>
     * 依赖 activity_order_unique 的 (activity_id, user_id, product_id) 唯一索引：
     * 首次抢占返回 true，重复投递/并发提交返回 false 且 existingOrderId 为已创建的订单 id
     *
     * @return true 表示本次抢占成功，false 表示已存在记录
     */
    @PostMapping("/order-unique")
    public Result<Boolean> tryAcquireOrderUnique(@RequestBody ActivityOrderUniqueDTO dto) {
        return Result.success(activityItemService.tryAcquireOrderUnique(dto));
    }

    /** 查询已存在的幂等记录（重复投递时取回订单 id） */
    @GetMapping("/order-unique")
    public Result<ActivityOrderUniqueDTO> queryOrderUnique(@RequestParam("activityId") Long activityId,
                                                           @RequestParam("userId") Long userId,
                                                           @RequestParam("productId") Long productId) {
        return Result.success(activityItemService.queryOrderUnique(activityId, userId, productId));
    }

    /** 回填幂等记录的订单 id（shop-service 落单成功后调用） */
    @PutMapping("/order-unique/order-id")
    public Result<Void> fillOrderId(@RequestParam("activityId") Long activityId,
                                    @RequestParam("userId") Long userId,
                                    @RequestParam("productId") Long productId,
                                    @RequestParam("orderId") Long orderId) {
        activityItemService.fillOrderId(activityId, userId, productId, orderId);
        return Result.success();
    }

    /**
     * 释放幂等记录（shop-service 在秒杀订单取消/支付超时后调用）
     * <p>
     * 订单取消后限购额度已归还，幂等记录必须一并清掉，用户才能重新参与秒杀
     */
    @DeleteMapping("/order-unique")
    public Result<Void> releaseOrderUnique(@RequestParam("activityId") Long activityId,
                                           @RequestParam("userId") Long userId,
                                           @RequestParam("productId") Long productId) {
        activityItemService.releaseOrderUnique(activityId, userId, productId);
        return Result.success();
    }

    /** 写入秒杀结果（shop-service 落单成功/失败后回传，供前端轮询） */
    @PutMapping("/seckill/result")
    public Result<Void> markSeckillResult(@RequestParam("token") String token,
                                          @RequestParam("userId") Long userId,
                                          @RequestParam("status") int status,
                                          @RequestParam(value = "orderId", required = false) Long orderId,
                                          @RequestParam(value = "message", required = false) String message) {
        seckillStockCache.writeResult(token, userId, null, null, status, orderId, message);
        return Result.success();
    }
}
