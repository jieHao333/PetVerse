package com.my.petverse.common.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.Getter;

/**
 * 订单类型枚举（标识订单来源的营销活动）
 */
@Getter
public enum OrderType {

    /** 普通订单（无活动） */
    NORMAL(0, "普通订单"),
    /** 活动价订单（限时折扣 / 满减，同步下单） */
    ACTIVITY(1, "活动订单"),
    /** 秒杀订单（Redis 预扣 + MQ 异步落单） */
    SECKILL(2, "秒杀订单");

    /** 类型编码，对应数据库字段 */
    @EnumValue
    @JsonValue
    private final int value;

    /** 类型名称 */
    private final String desc;

    OrderType(int value, String desc) {
        this.value = value;
        this.desc = desc;
    }

    /** 根据编码获取枚举，未知编码返回 null */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static OrderType of(Integer value) {
        if (value == null) {
            return null;
        }
        for (OrderType type : values()) {
            if (type.value == value) {
                return type;
            }
        }
        return null;
    }

    /** 根据编码获取类型名称，未知编码返回空串 */
    public static String desc(Integer value) {
        OrderType type = of(value);
        return type == null ? "" : type.desc;
    }

    /** 是否为秒杀订单 */
    public boolean isSeckill() {
        return this == SECKILL;
    }
}
