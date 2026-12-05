package com.my.petverse.common.mq.message;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * 秒杀库存回补消息：shop-service 在落单失败、订单超时取消、用户主动取消时发布，
 * promotion-service 消费后归还 Redis 预扣库存与限购计数（同一 token 只回补一次）
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SeckillReleaseMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 秒杀令牌（回补幂等键） */
    private String token;

    /** 用户 ID */
    private Long userId;

    /** 活动 ID */
    private Long activityId;

    /** 商品 ID */
    private Long productId;

    /** 回补数量 */
    private Integer quantity;

    /** 关联订单 ID（落单失败时为空） */
    private Long orderId;

    /** 回补原因：1-落单失败 2-超时取消 3-用户取消 */
    private Integer reason;

    /** 回补原因常量：落单失败（DB 库存不足等） */
    public static final int REASON_CREATE_FAILED = 1;

    /** 回补原因常量：订单支付超时自动取消 */
    public static final int REASON_TIMEOUT = 2;

    /** 回补原因常量：用户主动取消订单 */
    public static final int REASON_USER_CANCEL = 3;
}
