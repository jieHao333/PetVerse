package com.my.petverse.common.dto.promotion;

import com.my.petverse.common.enums.ActivityType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 新增/修改营销活动表单参数
 */
@Data
public class ActivityFormDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 活动 id，新增不需要传，更新必填 */
    private Long id;

    /** 活动名称 */
    @NotBlank(message = "活动名称不能为空")
    @Size(max = 50, min = 2, message = "活动名称长度需在2~50之间")
    private String name;

    /** 活动类型：1-限时折扣 2-满减 3-秒杀 */
    @NotNull(message = "活动类型不能为空")
    private ActivityType type;

    /**
     * 活动规则（JSON 字符串），金额单位为分。
     * 满减活动必填，示例：{"tiers":[{"threshold":20000,"discount":3000}]}
     */
    private String ruleJson;

    /** 活动开始时间 */
    @NotNull(message = "活动开始时间不能为空")
    private LocalDateTime beginTime;

    /** 活动结束时间 */
    @NotNull(message = "活动结束时间不能为空")
    private LocalDateTime endTime;

    /** 提前预热秒数（秒杀活动用），为空默认 300 */
    private Integer preheatSeconds;

    /** 是否可叠加优惠券：true-可叠加 false-不可叠加，为空默认 false */
    private Boolean joinCoupon;

    /** 是否热门活动，为空默认 false */
    private Boolean hot;

    /** 活动横幅图（OSS 地址） */
    private String bannerUrl;

    /** 活动说明 */
    @Size(max = 500, message = "活动说明不能超过500字")
    private String description;

    /** 活动商品列表（新增活动时一并配置） */
    private List<ActivityItemFormDTO> items;
}
