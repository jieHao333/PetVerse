package com.my.petverse.common.mq.message;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * 秒杀落单消息：promotion-service 完成 Redis 预扣后发布，
 * shop-service 消费后条件扣减活动库存并创建秒杀订单
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SeckillOrderMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 秒杀令牌（幂等键，与 Redis 结果 key、activity_order_unique.token 对应） */
    private String token;

    /** 用户 ID */
    private Long userId;

    /** 活动 ID */
    private Long activityId;

    /** 活动商品 ID */
    private Long activityItemId;

    /** 商品 ID */
    private Long productId;

    /** 商家 ID */
    private Long merchantId;

    /** 购买数量（本期秒杀固定为 1） */
    private Integer quantity;

    /** 活动价（分），落单金额以此为准 */
    private Long activityPriceCent;
}
