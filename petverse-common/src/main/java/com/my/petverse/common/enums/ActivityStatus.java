package com.my.petverse.common.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.Getter;

/**
 * 营销活动状态枚举（活动生命周期）
 */
@Getter
public enum ActivityStatus {

    /** 草稿（尚未发布，可任意修改） */
    DRAFT(0, "草稿"),
    /** 已发布（等待到点开始，秒杀活动此时会预热 Redis） */
    PUBLISHED(1, "已发布"),
    /** 进行中 */
    RUNNING(2, "进行中"),
    /** 已结束（到结束时间自动流转） */
    FINISHED(3, "已结束"),
    /** 已下线（运营紧急终止） */
    OFFLINE(4, "已下线");

    /** 状态编码，对应数据库字段 */
    @EnumValue
    @JsonValue
    private final int value;

    /** 状态名称 */
    private final String desc;

    ActivityStatus(int value, String desc) {
        this.value = value;
        this.desc = desc;
    }

    /** 根据编码获取枚举，未知编码返回 null */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ActivityStatus of(Integer value) {
        if (value == null) {
            return null;
        }
        for (ActivityStatus status : values()) {
            if (status.value == value) {
                return status;
            }
        }
        return null;
    }

    /** 根据编码获取状态名称，未知编码返回空串 */
    public static String desc(Integer value) {
        ActivityStatus status = of(value);
        return status == null ? "" : status.desc;
    }

    /** 是否允许下单（已发布与进行中均视为活动在售窗口内，具体时间由 beginTime/endTime 判定） */
    public boolean isSellable() {
        return this == PUBLISHED || this == RUNNING;
    }
}
