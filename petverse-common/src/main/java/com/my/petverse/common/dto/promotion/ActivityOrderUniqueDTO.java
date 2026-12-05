package com.my.petverse.common.dto.promotion;

import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;

/**
 * 活动下单幂等记录（shop-service 落单时与 promotion-service 交互的契约）
 */
@Data
@Accessors(chain = true)
public class ActivityOrderUniqueDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动 ID */
    private Long activityId;

    /** 用户 ID */
    private Long userId;

    /** 商品 ID */
    private Long productId;

    /** 购买数量 */
    private Integer quantity;

    /** 秒杀令牌 */
    private String token;

    /** 已创建的订单 ID（查询已有记录时返回） */
    private Long orderId;
}
