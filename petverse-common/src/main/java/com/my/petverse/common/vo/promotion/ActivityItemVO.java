package com.my.petverse.common.vo.promotion;

import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * 活动商品信息
 */
@Data
public class ActivityItemVO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动商品 id */
    private Long id;

    /** 活动 id */
    private Long activityId;

    /** 商品 id */
    private Long productId;

    /** 商家 id */
    private Long merchantId;

    /** 商品名称 */
    private String productName;

    /** 商品主图 */
    private String productImage;

    /** 活动价（元） */
    private BigDecimal activityPrice;

    /** 原价（元），用于展示划线价 */
    private BigDecimal originPrice;

    /** 活动库存 */
    private Integer stock;

    /** 已售数量 */
    private Integer soldNum;

    /** 每人限购数量 */
    private Integer limitPerUser;

    /** 活动页排序 */
    private Integer sort;
}
