package com.my.petverse.common.vo.promotion;

import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * 商品当前生效的活动信息（商品详情页 / 商品列表页展示活动价与划线价）
 */
@Data
public class ProductActivityVO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 商品 id */
    private Long productId;

    /** 活动 id */
    private Long activityId;

    /** 活动名称 */
    private String activityName;

    /** 活动类型：1-限时折扣 2-满减 3-秒杀 */
    private Integer activityType;

    /** 活动价（元） */
    private BigDecimal activityPrice;

    /** 原价（元），用于展示划线价 */
    private BigDecimal originPrice;

    /** 活动剩余库存 */
    private Integer stock;

    /** 每人限购数量 */
    private Integer limitPerUser;

    /** 活动开始时间（epoch 秒），前端倒计时以服务端时间为准 */
    private Long beginTimeEpoch;

    /** 活动结束时间（epoch 秒） */
    private Long endTimeEpoch;

    /** 是否为秒杀活动（前端据此决定是否展示秒杀按钮而非常规购买按钮） */
    private Boolean seckill;
}
