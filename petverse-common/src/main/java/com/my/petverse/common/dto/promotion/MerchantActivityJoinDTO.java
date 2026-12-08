package com.my.petverse.common.dto.promotion;

import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.math.BigDecimal;

/**
 * 商家报名活动商品的内部契约（shop-service → promotion-service）
 * <p>
 * 与前端入参 {@link MerchantActivityItemDTO} 的区别：这里带上了已校验的商家 id 与商品原价。
 * 活动库只存价格快照，promotion-service 拿不到商品数据，因此原价必须由 shop-service 传入
 */
@Data
@Accessors(chain = true)
public class MerchantActivityJoinDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动商品记录 id，修改/退出时使用 */
    private Long itemId;

    /** 商家 id（shop-service 校验归属后填入，promotion-service 据此判断报名记录归属） */
    private Long merchantId;

    /** 活动 id */
    private Long activityId;

    /** 商品 id */
    private Long productId;

    /** 活动价(元)，满减活动忽略此字段 */
    private BigDecimal activityPrice;

    /** 商品当前原价快照（元），由 shop-service 从商品库读取 */
    private BigDecimal originPrice;

    /** 活动库存 */
    private Integer stock;

    /** 每人限购，为空时取活动默认值（秒杀固定 1 件） */
    private Integer limitPerUser;
}
