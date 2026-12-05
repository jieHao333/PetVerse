package com.my.petverse.common.vo.promotion;

import lombok.Data;

import java.io.Serializable;

/**
 * 秒杀结果（前端轮询出参）
 */
@Data
public class SeckillResultVO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 秒杀令牌 */
    private String token;

    /** 处理状态：0-排队中 1-下单成功 2-下单失败 */
    private Integer status;

    /** 状态描述 */
    private String statusDesc;

    /** 订单 id（status=1 时有值） */
    private Long orderId;

    /** 失败原因（status=2 时有值） */
    private String message;

    /** 状态常量：排队中 */
    public static final int STATUS_QUEUING = 0;

    /** 状态常量：下单成功 */
    public static final int STATUS_SUCCESS = 1;

    /** 状态常量：下单失败 */
    public static final int STATUS_FAILED = 2;

    /** 构造排队中结果 */
    public static SeckillResultVO queuing(String token) {
        SeckillResultVO vo = new SeckillResultVO();
        vo.setToken(token);
        vo.setStatus(STATUS_QUEUING);
        vo.setStatusDesc("排队中，请稍候");
        return vo;
    }
}
