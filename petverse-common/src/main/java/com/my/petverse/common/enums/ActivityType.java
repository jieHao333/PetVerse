package com.my.petverse.common.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.Getter;

/**
 * 营销活动类型枚举
 * <p>
 * 三类活动共用同一套活动模型（activity / activity_item），
 * 区别只在下单入口：限时折扣与满减走同步常规链路，秒杀走 Redis 预扣 + MQ 异步落单
 */
@Getter
public enum ActivityType {

    /** 限时折扣：活动价直降，同步下单 */
    DISCOUNT(1, "限时折扣"),
    /** 满减：订单级阶梯满减，同步下单 */
    FULL_REDUCTION(2, "满减"),
    /** 秒杀：限量限购，Redis 预扣 + MQ 异步落单 */
    SECKILL(3, "秒杀");

    /** 类型编码，对应数据库字段 */
    @EnumValue
    @JsonValue
    private final int value;

    /** 类型名称 */
    private final String desc;

    ActivityType(int value, String desc) {
        this.value = value;
        this.desc = desc;
    }

    /** 根据编码获取枚举，未知编码返回 null */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ActivityType of(Integer value) {
        if (value == null) {
            return null;
        }
        for (ActivityType type : values()) {
            if (type.value == value) {
                return type;
            }
        }
        return null;
    }

    /** 根据编码获取类型名称，未知编码返回空串 */
    public static String desc(Integer value) {
        ActivityType type = of(value);
        return type == null ? "" : type.desc;
    }

    /** 是否为秒杀活动（秒杀走独立高并发链路） */
    public boolean isSeckill() {
        return this == SECKILL;
    }
}
