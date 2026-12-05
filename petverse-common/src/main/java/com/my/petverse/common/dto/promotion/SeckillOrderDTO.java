package com.my.petverse.common.dto.promotion;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

import java.io.Serializable;

/**
 * 秒杀下单请求参数
 */
@Data
public class SeckillOrderDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 购买数量，本期秒杀每人每商品限购 1 件，仅允许传 1 */
    @Min(value = 1, message = "购买数量必须大于0")
    @Max(value = 1, message = "秒杀商品每人限购1件")
    private Integer quantity = 1;
}
