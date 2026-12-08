package com.my.petverse.common.vo.promotion;

import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 商家视角的活动信息：可报名活动 + 本店报名情况
 */
@Data
@Accessors(chain = true)
public class MerchantActivityVO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动 ID */
    private Long activityId;

    /** 活动名称 */
    private String name;

    /** 活动类型：1-限时折扣 2-满减 3-秒杀 */
    private Integer type;

    /** 活动状态：1-已发布 2-进行中 */
    private Integer status;

    /** 活动规则描述（满减阶梯等） */
    private String ruleDesc;

    /** 活动开始时间 */
    private LocalDateTime beginTime;

    /** 活动结束时间 */
    private LocalDateTime endTime;

    /** 活动开始时间（epoch 秒） */
    private Long beginTimeEpoch;

    /** 活动结束时间（epoch 秒） */
    private Long endTimeEpoch;

    /** 是否可叠加优惠券 */
    private Boolean joinCoupon;

    /** 本店已报名商品数 */
    private Integer joinedCount;

    /** 是否还能报名（活动未结束且未下线） */
    private Boolean joinable;

    /** 本店报名的商品明细（仅查询本店报名记录时返回） */
    private List<MerchantActivityItemVO> items;
}
