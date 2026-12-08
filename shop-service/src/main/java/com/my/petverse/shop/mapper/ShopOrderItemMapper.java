package com.my.petverse.shop.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.my.petverse.common.entity.shop.ShopOrderItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 订单明细 Mapper
 */
@Mapper
public interface ShopOrderItemMapper extends BaseMapper<ShopOrderItem> {

    /**
     * 统计用户在某活动中已购买指定商品的数量（不含已取消订单）
     * <p>
     * 常规活动（限时折扣 / 满减）没有秒杀那套幂等记录，每人限购只能靠下单前汇总已购数量兜底；
     * shop_order 上有 (activity_id, user_id) 联合索引，按活动 + 用户过滤后再按商品汇总代价很小
     *
     * @param userId          买家用户ID
     * @param activityId      活动ID
     * @param productId       商品ID
     * @param cancelledStatus 已取消状态码（取消的订单不再占用限购额度）
     * @return 已购数量，无记录返回 0
     */
    @Select("""
            SELECT COALESCE(SUM(oi.quantity), 0)
            FROM shop_order_item oi
            JOIN shop_order o ON o.id = oi.order_id
            WHERE o.user_id = #{userId}
              AND o.activity_id = #{activityId}
              AND oi.product_id = #{productId}
              AND o.status <> #{cancelledStatus}
              AND o.deleted = 0
              AND oi.deleted = 0
            """)
    Integer sumActivityPurchasedQuantity(@Param("userId") Long userId,
                                         @Param("activityId") Long activityId,
                                         @Param("productId") Long productId,
                                         @Param("cancelledStatus") int cancelledStatus);
}
