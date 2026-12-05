package com.my.petverse.common.entity.promotion;

import com.baomidou.mybatisplus.annotation.TableName;
import com.my.petverse.common.entity.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

/**
 * 活动下单幂等记录实体，对应数据库表 activity_order_unique
 * <p>
 * 依赖唯一索引 (activity_id, user_id, product_id) 在 DB 层保证
 * 同一用户对同一活动商品只会产生一笔秒杀订单，作为消息重复投递与并发提交的最终兜底，
 * 不依赖多实例不共享的内存去重器。
 * <p>
 * 注意：该唯一索引意味着秒杀每人每商品限购 1 件。
 * 若后续要支持多件，需改为累计表 + 行锁累加校验。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@Accessors(chain = true)
@TableName("activity_order_unique")
public class ActivityOrderUnique extends BaseEntity {

    /** 活动 ID */
    private Long activityId;

    /** 用户 ID */
    private Long userId;

    /** 商品 ID */
    private Long productId;

    /** 落单成功后回填的订单 ID */
    private Long orderId;

    /** 购买数量 */
    private Integer quantity;

    /** 秒杀令牌（与 Redis 结果 key 对应，用于幂等回补） */
    private String token;
}
