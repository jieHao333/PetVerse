package com.my.petverse.common.dto.promotion;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * 商家报名活动商品的参数（前端入参）
 * <p>
 * 商家只填自己的商品、活动价与活动库存，活动本身（时间、类型、规则）由平台管理员创建。
 * 商品归属、上架状态与实际原价由 shop-service 校验后转成内部契约，发给 promotion-service
 */
@Data
public class MerchantActivityItemDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 商品 ID（必须是本店铺已上架商品） */
    @NotNull(message = "商品ID不能为空")
    private Long productId;

    /**
     * 活动价(元)：限时折扣 / 秒杀的成交价，必须低于商品原价；
     * 满减活动不需要填写（商品单价不变，优惠按订单阶梯抵扣），传了也会被忽略
     */
    @DecimalMin(value = "0.01", message = "活动价必须大于0")
    private BigDecimal activityPrice;

    /** 活动库存（商家可售数量，独立于商品常规库存） */
    @NotNull(message = "活动库存不能为空")
    @Min(value = 1, message = "活动库存必须大于0")
    private Integer stock;

    /** 每人限购，为空时取活动默认值（秒杀固定 1 件） */
    @Min(value = 1, message = "限购数量必须大于0")
    private Integer limitPerUser;
}
