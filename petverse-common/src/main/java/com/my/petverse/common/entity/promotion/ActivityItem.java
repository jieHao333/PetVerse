package com.my.petverse.common.entity.promotion;

import com.baomidou.mybatisplus.annotation.TableName;
import com.my.petverse.common.entity.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.math.BigDecimal;

/**
 * 活动商品实体，对应数据库表 activity_item
 * <p>
 * 活动库存独立于 product.stock：秒杀扣的是本表 stock，不影响商品常规售卖。
 * 这样秒杀库存泄漏不会波及常规交易，活动库存也可由运营独立配置营销配额。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@Accessors(chain = true)
@TableName("activity_item")
public class ActivityItem extends BaseEntity {

    /** 活动 ID */
    private Long activityId;

    /** 商品 ID */
    private Long productId;

    /** 商家 ID（冗余，避免跨库查询） */
    private Long merchantId;

    /** 活动价（元） */
    private BigDecimal activityPrice;

    /** 原价快照（元），用于展示划线价 */
    private BigDecimal originPrice;

    /** 活动库存 */
    private Integer stock;

    /** 已售数量（DB 侧防超卖兜底依据） */
    private Integer soldNum;

    /** 每人限购数量（秒杀活动固定为 1） */
    private Integer limitPerUser;

    /** 活动页排序，越小越靠前 */
    private Integer sort;
}
