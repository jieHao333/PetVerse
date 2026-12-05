package com.my.petverse.promotion.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.my.petverse.common.mq.MqMessages;
import com.my.petverse.common.mq.MqQueues;
import com.my.petverse.common.mq.MqTopics;
import com.my.petverse.common.mq.RabbitMqConfig;
import com.my.petverse.common.mq.message.SeckillReleaseMessage;
import com.my.petverse.promotion.cache.SeckillStockCache;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.ExchangeTypes;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.Argument;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 秒杀库存回补消费者：shop-service 在落单失败、订单超时取消、用户主动取消时发出消息，
 * 本消费者归还 Redis 预扣库存与限购计数。
 * <p>
 * 幂等由 seckill_release.lua 中的 SETNX 标记保证（同一 token 只回补一次），
 * 因此重复投递安全；消费失败抛异常触发容器重试，重试耗尽转入死信队列由人工排查
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "petverse.mq", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SeckillReleaseConsumer {

    private final SeckillStockCache seckillStockCache;

    private final ObjectMapper objectMapper;

    @RabbitListener(
            bindings = @QueueBinding(
                    value = @Queue(value = MqQueues.SECKILL_RELEASE, durable = "true",
                            arguments = {
                                    @Argument(name = MqQueues.ARG_DEAD_LETTER_EXCHANGE,
                                            value = MqQueues.DEAD_LETTER_EXCHANGE),
                                    @Argument(name = MqQueues.ARG_DEAD_LETTER_ROUTING_KEY,
                                            value = MqQueues.SECKILL_RELEASE)}),
                    exchange = @Exchange(value = MqTopics.SECKILL_RELEASE,
                            type = ExchangeTypes.TOPIC, durable = "true"),
                    key = MqTopics.TAG_SECKILL_RELEASE),
            containerFactory = RabbitMqConfig.LISTENER_FACTORY)
    public void onMessage(Message message) {
        SeckillReleaseMessage msg;
        try {
            msg = objectMapper.readValue(MqMessages.body(message), SeckillReleaseMessage.class);
        } catch (Exception e) {
            log.error("解析秒杀库存回补消息失败，msgId={}", MqMessages.messageId(message), e);
            return;
        }
        if (msg.getToken() == null || msg.getUserId() == null
                || msg.getActivityId() == null || msg.getProductId() == null) {
            log.error("秒杀库存回补消息字段缺失，msgId={}", MqMessages.messageId(message));
            return;
        }
        int quantity = msg.getQuantity() == null || msg.getQuantity() <= 0 ? 1 : msg.getQuantity();
        seckillStockCache.release(msg.getToken(), msg.getUserId(), msg.getActivityId(),
                msg.getProductId(), quantity);
    }
}
