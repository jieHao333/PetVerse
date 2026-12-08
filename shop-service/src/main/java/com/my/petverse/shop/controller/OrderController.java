package com.my.petverse.shop.controller;

import com.my.petverse.common.context.UserContext;
import com.my.petverse.common.dto.shop.OrderActivityPreviewDTO;
import com.my.petverse.common.dto.shop.OrderBuyNowDTO;
import com.my.petverse.common.dto.shop.OrderCreateDTO;
import com.my.petverse.common.dto.shop.OrderPageQueryDTO;
import com.my.petverse.common.result.PageResult;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.vo.shop.OrderActivityPreviewVO;
import com.my.petverse.common.vo.shop.OrderVO;
import com.my.petverse.shop.service.OrderService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 订单接口控制器（买家端，所有登录用户可访问）
 * 流程：购物车结算下单（待支付）→ 模拟支付（生成取货码）→ 到店取货核销完成
 */
@RestController
@RequestMapping("/shop/order")
@RequiredArgsConstructor
public class OrderController {

    private final OrderService orderService;

    /** 从购物车勾选商品创建订单（同一店铺，扣库存，待支付） */
    @PostMapping
    public Result<OrderVO> create(@RequestBody @Valid OrderCreateDTO dto) {
        return Result.success(orderService.createOrder(UserContext.getUserId(), dto));
    }

    /** 直接购买下单（商品详情页立即购买，不经过购物车，扣库存，待支付） */
    @PostMapping("/buy-now")
    public Result<OrderVO> buyNow(@RequestBody @Valid OrderBuyNowDTO dto) {
        return Result.success(orderService.buyNow(UserContext.getUserId(), dto));
    }

    /**
     * 活动优惠试算（确认订单时预览满减抵扣，不落单、不扣库存）
     * <p>
     * 与下单共用同一套试算逻辑，避免「确认订单」显示的金额和实际成单不一致
     */
    @PostMapping("/activity-preview")
    public Result<OrderActivityPreviewVO> previewActivity(@RequestBody @Valid OrderActivityPreviewDTO dto) {
        return Result.success(orderService.previewActivity(dto));
    }

    /** 支付订单（模拟支付，成功后生成取货码） */
    @PostMapping("/{id}/pay")
    public Result<OrderVO> pay(@PathVariable("id") Long id) {
        return Result.success(orderService.payOrder(UserContext.getUserId(), id));
    }

    /** 取消订单（仅待支付可取消，回补库存） */
    @PostMapping("/{id}/cancel")
    public Result<Boolean> cancel(@PathVariable("id") Long id) {
        return Result.success(orderService.cancelOrder(UserContext.getUserId(), id));
    }

    /** 分页查询我的订单（支持状态筛选） */
    @GetMapping("/page")
    public Result<PageResult<OrderVO>> page(@Valid OrderPageQueryDTO dto) {
        return Result.success(orderService.pageMine(UserContext.getUserId(), dto));
    }

    /**
     * 查询我在某活动商品上已购买的数量（商品详情页展示「还可购买 N 件」用）
     * <p>
     * 只返回已购数量，限购额度由活动配置决定；真正的限购拦截在下单时执行
     */
    @GetMapping("/activity-purchased")
    public Result<Integer> countActivityPurchased(@RequestParam("activityId") Long activityId,
                                                  @RequestParam("productId") Long productId) {
        return Result.success(
                orderService.countActivityPurchased(UserContext.getUserId(), activityId, productId));
    }

    /** 查询订单详情（仅本人可见） */
    @GetMapping("/{id}")
    public Result<OrderVO> detail(@PathVariable("id") Long id) {
        return Result.success(orderService.getMyOrder(UserContext.getUserId(), id));
    }
}
