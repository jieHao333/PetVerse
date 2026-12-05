package com.my.petverse.common.vo.promotion;

import com.my.petverse.common.enums.ActivityStatus;
import com.my.petverse.common.enums.ActivityType;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 活动信息（用户端与管理端共用）
 */
@Data
public class ActivityVO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动 id */
    private Long id;

    /** 活动名称 */
    private String name;

    /** 活动类型：1-限时折扣 2-满减 3-秒杀 */
    private ActivityType type;

    /** 活动状态：0-草稿 1-已发布 2-进行中 3-已结束 4-已下线 */
    private ActivityStatus status;

    /** 活动规则（JSON 字符串），满减阶梯信息 */
    private String ruleJson;

    /** 活动规则描述（展示用） */
    private String ruleDesc;

    /** 活动开始时间 */
    private LocalDateTime beginTime;

    /** 活动结束时间 */
    private LocalDateTime endTime;

    /** 活动开始时间（epoch 秒），前端倒计时以服务端时间为准，避免客户端时钟偏差 */
    private Long beginTimeEpoch;

    /** 活动结束时间（epoch 秒） */
    private Long endTimeEpoch;

    /** 是否可叠加优惠券 */
    private Boolean joinCoupon;

    /** 是否热门活动 */
    private Boolean hot;

    /** 活动横幅图 */
    private String bannerUrl;

    /** 活动说明 */
    private String description;

    /** 活动商品列表 */
    private List<ActivityItemVO> items;
}
