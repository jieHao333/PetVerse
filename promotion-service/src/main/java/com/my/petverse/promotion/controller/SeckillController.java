package com.my.petverse.promotion.controller;

import com.my.petverse.common.dto.promotion.SeckillOrderDTO;
import com.my.petverse.common.result.Result;
import com.my.petverse.common.vo.promotion.SeckillResultVO;
import com.my.petverse.promotion.service.SeckillService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 秒杀接口控制器（用户端，需登录；网关不加入白名单）
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/promotion/seckill")
public class SeckillController {

    private final SeckillService seckillService;

    /**
     * 秒杀下单：Redis 预扣成功后发 MQ 异步落单，立即返回「排队中」+ token
     * （不加入网关 public-get-paths，必须登录态访问）
     */
    @PostMapping("/{activityId}/items/{productId}/order")
    public Result<SeckillResultVO> seckill(@PathVariable("activityId") Long activityId,
                                           @PathVariable("productId") Long productId,
                                           @RequestBody(required = false) @Valid SeckillOrderDTO dto) {
        return Result.success(seckillService.seckill(activityId, productId, dto));
    }

    /** 轮询秒杀结果（校验 token 归属，防止越权） */
    @GetMapping("/result/{token}")
    public Result<SeckillResultVO> queryResult(@PathVariable("token") String token) {
        return Result.success(seckillService.queryResult(token));
    }
}
