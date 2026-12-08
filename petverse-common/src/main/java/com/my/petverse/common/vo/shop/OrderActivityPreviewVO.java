package com.my.petverse.common.vo.shop;

import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * 活动优惠试算结果（下单前预览用）
 */
@Data
public class OrderActivityPreviewVO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 商品金额合计(元)：限时折扣/秒杀已按活动价计，满减按原价计 */
    private BigDecimal totalAmount;

    /** 活动优惠金额(元)：满减按阶梯抵扣；限时折扣/秒杀为 0（优惠已体现在单价里） */
    private BigDecimal activityDiscountAmount;

    /** 应付金额(元)：商品金额 - 活动优惠，未扣优惠券 */
    private BigDecimal payAmount;

    /** 活动优惠说明，如「满200元减30元」 */
    private String rule;
}
