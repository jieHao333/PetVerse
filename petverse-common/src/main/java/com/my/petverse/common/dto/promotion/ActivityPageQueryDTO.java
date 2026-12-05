package com.my.petverse.common.dto.promotion;

import com.my.petverse.common.dto.base.BasePageQuery;
import com.my.petverse.common.enums.ActivityStatus;
import com.my.petverse.common.enums.ActivityType;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serializable;

/**
 * 活动分页查询参数
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class ActivityPageQueryDTO extends BasePageQuery implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动名称（模糊查询） */
    private String name;

    /** 活动类型，为空查询全部 */
    private ActivityType type;

    /** 活动状态，为空查询全部 */
    private ActivityStatus status;
}
