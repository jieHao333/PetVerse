package com.my.petverse.common.dto.promotion;

import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.util.List;

/**
 * 活动优惠试算入参（shop-service 下单时组装并传给 promotion-service），金额单位为分
 */
@Data
@Accessors(chain = true)
public class ActivityDiscountQueryDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动 ID */
    private Long activityId;

    /** 订单商品清单（price 为该行小计：单价 × 数量，单位分，与优惠券试算入参口径一致） */
    private List<OrderProductDTO> productList;
}
