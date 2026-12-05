package com.my.petverse.common.entity.promotion;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.my.petverse.common.entity.BaseEntity;
import com.my.petverse.common.enums.ActivityStatus;
import com.my.petverse.common.enums.ActivityType;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;

/**
 * 营销活动实体，对应数据库表 activity
 * <p>
 * 限时折扣 / 满减 / 秒杀三类活动共用该模型，区别只在 type 字段：
 * 秒杀活动会额外预热 Redis 活动库存并走异步落单链路
 */
@Data
@EqualsAndHashCode(callSuper = true)
@Accessors(chain = true)
@TableName("activity")
public class Activity extends BaseEntity {

    /** 活动名称 */
    @TableField("`name`")
    private String name;

    /** 活动类型：1-限时折扣 2-满减 3-秒杀 */
    private ActivityType type;

    /** 活动状态：0-草稿 1-已发布 2-进行中 3-已结束 4-已下线 */
    private ActivityStatus status;

    /**
     * 活动规则（JSON），金额单位为分。
     * 满减活动示例：{"tiers":[{"threshold":20000,"discount":3000},{"threshold":50000,"discount":8000}]}
     * 限时折扣与秒杀活动不使用该字段（优惠体现在 activity_item.activityPrice）
     */
    private String ruleJson;

    /** 活动开始时间 */
    private LocalDateTime beginTime;

    /** 活动结束时间 */
    private LocalDateTime endTime;

    /** 提前预热秒数（秒杀活动用），默认 300 即提前 5 分钟预热 Redis */
    private Integer preheatSeconds;

    /** 是否可叠加优惠券：false-不可叠加 true-可叠加 */
    private Boolean joinCoupon;

    /** 活动级每人每商品限购兜底值（秒杀活动固定为 1） */
    private Integer limitPerUser;

    /** 是否热门活动：false-否 true-是 */
    private Boolean hot;

    /** 活动横幅图（OSS 地址） */
    private String bannerUrl;

    /** 活动说明 */
    private String description;
}
