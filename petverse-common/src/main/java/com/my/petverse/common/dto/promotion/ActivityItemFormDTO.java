package com.my.petverse.common.dto.promotion;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * 活动商品配置参数
 */
@Data
public class ActivityItemFormDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动商品 id（修改已有活动商品时传） */
    private Long id;

    /** 商品 ID */
    @NotNull(message = "商品ID不能为空")
    private Long productId;

    /** 商家 ID */
    @NotNull(message = "商家ID不能为空")
    private Long merchantId;

    /**
     * 活动价（元）：限时折扣 / 秒杀的成交价；
     * 满减活动无需填写（商品单价不变，优惠按订单阶梯抵扣），传了会按原价覆盖
     */
    @DecimalMin(value = "0.01", message = "活动价必须大于0")
    private BigDecimal activityPrice;

    /** 原价（元），用于展示划线价 */
    @NotNull(message = "原价不能为空")
    @DecimalMin(value = "0.01", message = "原价必须大于0")
    private BigDecimal originPrice;

    /** 活动库存 */
    @NotNull(message = "活动库存不能为空")
    @Min(value = 0, message = "活动库存不能为负数")
    private Integer stock;

    /** 每人限购数量，秒杀活动固定为 1（为空时取活动级 limitPerUser） */
    @Min(value = 1, message = "每人限购数量必须大于0")
    private Integer limitPerUser;

    /** 活动页排序，越小越靠前 */
    private Integer sort;
}
