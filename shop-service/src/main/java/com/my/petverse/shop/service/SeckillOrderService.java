package com.my.petverse.shop.service;

import com.my.petverse.common.mq.message.SeckillOrderMessage;

/**
 * 秒杀落单服务接口（shop-service 消费 seckill-order 消息后调用）
 */
public interface SeckillOrderService {

    /**
     * 根据秒杀消息创建订单
     * <p>
     * 幂等由 activity_order_unique 唯一索引保证：重复投递时直接返回已创建的订单 id。
     * 落单失败（DB 库存不足、商品下架等）时发 seckill-release 消息回补 Redis 并标记结果为失败
     *
     * @param msg 秒杀落单消息
     * @return 订单 id，落单失败返回 null
     */
    Long createOrderFromSeckill(SeckillOrderMessage msg);
}
