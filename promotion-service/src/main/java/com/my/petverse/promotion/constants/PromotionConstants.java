package com.my.petverse.promotion.constants;

/**
 * 促销服务 Redis Key 与错误消息常量
 */
public interface PromotionConstants {

    /** 兑换码序列号自增键（INCR 生成全局递增序列号） */
    String COUPON_CODE_SERIAL_KEY = "coupon:code:serial";

    /** 兑换码已兑换标记（BitMap，位偏移 = 兑换码序列号） */
    String COUPON_CODE_MAP_KEY = "coupon:code:map";

    /** 优惠券发放信息缓存前缀（Hash：issueBeginTime/issueEndTime/totalNum/userLimit） */
    String COUPON_CACHE_KEY_PREFIX = "prs:coupon:";

    /** 用户领券计数缓存前缀（Hash：field=userId，value=已领数量） */
    String USER_COUPON_CACHE_KEY_PREFIX = "prs:user:coupon:";

    /** 兑换码序列号 → 优惠券 id 的区间索引（ZSet，member=couponId，score=最大序列号） */
    String COUPON_RANGE_KEY = "coupon:code:range";

    /** 领券 Lua 脚本错误消息（返回值 1~4 对应下标 0~3） */
    String[] RECEIVE_COUPON_ERROR_MSG = {
            "活动未开始",
            "库存不足",
            "活动已经结束",
            "领取次数过多",
    };

    /** 兑换码 Lua 脚本错误消息（返回值 1~5 对应下标 0~4） */
    String[] EXCHANGE_COUPON_ERROR_MSG = {
            "兑换码已兑换",
            "无效兑换码",
            "活动未开始",
            "活动已经结束",
            "领取次数过多",
    };

    /** 兑换码格式（Base32 自定义码表，50bit 明文 → 10 位字符） */
    String COUPON_CODE_PATTERN = "^[6CSB7H8DAKXZF3N95RTMVUQG2YE4JWPL]{10}$";

    // ---------- 营销活动与秒杀 ----------

    /** 秒杀活动商品缓存前缀（Hash：beginTime/endTime/stock/limitPerUser/activityPrice） */
    String SECKILL_ITEM_KEY_PREFIX = "prs:seckill:item:";

    /** 秒杀用户已购计数前缀（Hash：field=userId，value=已购数量） */
    String SECKILL_USER_KEY_PREFIX = "prs:seckill:user:";

    /** 秒杀结果缓存前缀（Hash：status/userId/activityId/productId/orderId/msg），前端轮询用 */
    String SECKILL_RESULT_KEY_PREFIX = "prs:seckill:result:";

    /** 秒杀库存回补幂等标记前缀（String，SETNX 保证同一 token 只回补一次） */
    String SECKILL_RELEASED_KEY_PREFIX = "prs:seckill:released:";

    /** 秒杀接口防刷计数前缀（String，INCR + EXPIRE 1 秒） */
    String SECKILL_RATE_LIMIT_KEY_PREFIX = "prs:seckill:ratelimit:";

    /** 活动已预热标记前缀（String，避免预热任务重复写入 Redis） */
    String SECKILL_PREHEATED_KEY_PREFIX = "prs:seckill:preheated:";

    /** 秒杀结果缓存 TTL（秒）：30 分钟，前端轮询窗口 */
    long SECKILL_RESULT_TTL_SECONDS = 1800L;

    /** 秒杀回补幂等标记 TTL（秒）：1 天 */
    long SECKILL_RELEASED_TTL_SECONDS = 86400L;

    /** 活动商品 Hash 字段名：活动开始时间（epoch 秒） */
    String FIELD_BEGIN_TIME = "beginTime";

    /** 活动商品 Hash 字段名：活动结束时间（epoch 秒） */
    String FIELD_END_TIME = "endTime";

    /** 活动商品 Hash 字段名：活动库存 */
    String FIELD_STOCK = "stock";

    /** 活动商品 Hash 字段名：每人限购 */
    String FIELD_LIMIT_PER_USER = "limitPerUser";

    /** 活动商品 Hash 字段名：活动价（分） */
    String FIELD_ACTIVITY_PRICE = "activityPrice";

    /** 秒杀结果 Hash 字段名：处理状态（0-排队中 1-成功 2-失败） */
    String FIELD_STATUS = "status";

    /** 秒杀结果 Hash 字段名：用户 id（用于防越权查询） */
    String FIELD_USER_ID = "userId";

    /** 秒杀结果 Hash 字段名：订单 id */
    String FIELD_ORDER_ID = "orderId";

    /** 秒杀结果 Hash 字段名：失败原因 */
    String FIELD_MSG = "msg";

    /** 秒杀预扣 Lua 脚本错误消息（返回值 1~5 对应下标 0~4） */
    String[] SECKILL_DEDUCT_ERROR_MSG = {
            "活动繁忙，请稍后再试",
            "活动尚未开始",
            "活动已结束",
            "商品已售罄",
            "每人限购1件，您已参与过该活动",
    };

    /** 秒杀预扣 Lua 脚本返回值：活动未预热或已失效 */
    int SECKILL_RESULT_NOT_PREHEATED = 1;

    /** 秒杀预扣 Lua 脚本返回值：活动未开始 */
    int SECKILL_RESULT_NOT_START = 2;

    /** 秒杀预扣 Lua 脚本返回值：活动已结束 */
    int SECKILL_RESULT_ENDED = 3;

    /** 秒杀预扣 Lua 脚本返回值：库存不足 */
    int SECKILL_RESULT_SOLD_OUT = 4;

    /** 秒杀预扣 Lua 脚本返回值：超出限购 */
    int SECKILL_RESULT_LIMIT_EXCEEDED = 5;

    /** 秒杀预扣 Lua 脚本返回值：预扣成功 */
    int SECKILL_RESULT_OK = 0;
}
