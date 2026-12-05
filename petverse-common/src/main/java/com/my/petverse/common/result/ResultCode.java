package com.my.petverse.common.result;

import lombok.Getter;

/**
 * 统一返回状态码枚举
 */
@Getter
public enum ResultCode {

    /** 操作成功 */
    SUCCESS(200, "操作成功"),
    /** 请求参数错误 */
    BAD_REQUEST(400, "请求参数错误"),
    /** 未授权 */
    UNAUTHORIZED(401, "未授权"),
    /** 禁止访问 */
    FORBIDDEN(403, "禁止访问"),
    /** 资源不存在 */
    NOT_FOUND(404, "资源不存在"),
    /** 请求过于频繁 */
    TOO_MANY_REQUESTS(429, "请求过于频繁"),
    /** 服务器内部错误 */
    INTERNAL_ERROR(500, "服务器内部错误"),

    // ---------- 营销活动与秒杀业务码（前端需据此区分「排队中」与「失败」） ----------

    /** 商品已售罄 */
    SOLD_OUT(1001, "商品已售罄"),
    /** 活动尚未开始 */
    ACTIVITY_NOT_START(1002, "活动尚未开始"),
    /** 活动已结束 */
    ACTIVITY_ENDED(1003, "活动已结束"),
    /** 超出限购数量 */
    LIMIT_EXCEEDED(1004, "超出限购数量"),
    /** 秒杀排队中，请稍后查看结果 */
    SECKILL_QUEUING(1005, "排队中，请稍后查看结果");

    /** 状态码 */
    private final int code;

    /** 提示信息 */
    private final String msg;

    ResultCode(int code, String message) {
        this.code = code;
        this.msg = message;
    }
}
