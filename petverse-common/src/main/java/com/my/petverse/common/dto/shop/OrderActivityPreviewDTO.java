package com.my.petverse.common.dto.shop;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * 活动优惠试算参数（下单前预览，不落单、不扣库存）
 * <p>
 * 商品详情页与购物车确认订单时调用，用于展示满减抵扣金额，
 * 让买家在提交订单前就看到真实应付金额
 */
@Data
public class OrderActivityPreviewDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动ID */
    @NotNull(message = "活动ID不能为空")
    private Long activityId;

    /** 参与试算的商品明细（同一活动内） */
    @Valid
    @NotEmpty(message = "请选择要试算的商品")
    private List<Item> items;

    /** 试算商品行 */
    @Data
    public static class Item implements Serializable {

        private static final long serialVersionUID = 1L;

        /** 商品ID */
        @NotNull(message = "商品ID不能为空")
        private Long productId;

        /** 购买数量 */
        @NotNull(message = "购买数量不能为空")
        @Min(value = 1, message = "购买数量不能小于1")
        private Integer quantity;
    }
}
