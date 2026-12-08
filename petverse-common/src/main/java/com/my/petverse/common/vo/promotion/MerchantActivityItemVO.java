package com.my.petverse.common.vo.promotion;

import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 商家报名的活动商品明细
 * <p>
 * 活动域字段（活动名/类型/结束时间）由 promotion-service 填充，
 * 商品域字段（名称/主图/原价）由 shop-service 回填，两边各自只写自己库里的数据
 */
@Data
@Accessors(chain = true)
public class MerchantActivityItemVO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动商品记录 id */
    private Long id;

    /** 活动 ID */
    private Long activityId;

    /** 活动名称 */
    private String activityName;

    /** 活动类型：1-限时折扣 2-满减 3-秒杀 */
    private Integer activityType;

    /** 商品 ID */
    private Long productId;

    /** 商品名称 */
    private String productName;

    /** 商品主图 */
    private String productImage;

    /** 商品原价(元) */
    private BigDecimal originPrice;

    /** 活动价(元) */
    private BigDecimal activityPrice;

    /** 活动库存 */
    private Integer stock;

    /** 已售数量 */
    private Integer soldNum;

    /** 每人限购 */
    private Integer limitPerUser;

    /** 活动结束时间 */
    private LocalDateTime endTime;

    /** 活动是否已结束（结束后不可修改） */
    private Boolean ended;
}
