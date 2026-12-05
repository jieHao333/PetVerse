package com.my.petverse.promotion.service;

import com.my.petverse.common.dto.promotion.SeckillOrderDTO;
import com.my.petverse.common.vo.promotion.SeckillResultVO;

/**
 * 秒杀服务接口（交易域）
 * <p>
 * 只负责秒杀交易本身：预扣 → 发 MQ 异步落单 → 结果查询。
 * 活动生命周期（发布、下线、预热、状态流转）属于 {@link ActivityService}，
 * 本接口单向依赖活动域读取活动有效性，活动域不反向依赖本接口
 */
public interface SeckillService {

    /** 秒杀下单：Redis 预扣成功后发 MQ 落单，立即返回排队中 token */
    SeckillResultVO seckill(Long activityId, Long productId, SeckillOrderDTO dto);

    /** 查询秒杀结果（前端轮询，校验 token 归属防止越权） */
    SeckillResultVO queryResult(String token);
}
