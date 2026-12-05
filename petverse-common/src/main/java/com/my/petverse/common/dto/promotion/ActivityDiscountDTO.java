package com.my.petverse.common.dto.promotion;

import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

/**
 * 活动优惠试算出参，金额单位为分
 */
@Data
@Accessors(chain = true)
public class ActivityDiscountDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动 ID */
    private Long activityId;

    /** 活动类型：1-限时折扣 2-满减 3-秒杀 */
    private Integer activityType;

    /** 是否可叠加优惠券 */
    private Boolean joinCoupon;

    /** 活动规则描述（展示用，如「满200元减30元」） */
    private String rule;

    /** 满减优惠金额（分），限时折扣/秒杀活动为 0（优惠已体现在活动价） */
    private Integer discountAmount = 0;

    /**
     * 各商品的成交单价（分）：限时折扣/秒杀活动为活动价，满减活动为原价。
     * key 是商品 id，value 是单价（分）
     */
    private Map<Long, Integer> unitPriceMap = new HashMap<>();

    /** 活动价（元）映射，供 shop-service 直接使用，key 是商品 id */
    private Map<Long, BigDecimal> activityPriceMap = new HashMap<>();
}
