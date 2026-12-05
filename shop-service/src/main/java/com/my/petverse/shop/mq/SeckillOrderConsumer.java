package com.my.petverse.shop.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.my.petverse.common.mq.MqMessages;
import com.my.petverse.common.mq.MqQueues;
import com.my.petverse.common.mq.MqTopics;
import com.my.petverse.common.mq.message.SeckillOrderMessage;
import com.my.petverse.shop.config.SeckillMqConfig;
import com.my.petverse.shop.service.SeckillOrderService;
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
 * 秒杀落单消费者：promotion-service 完成 Redis 预扣后发出的消息在此异步落库。
 * <p>
 * 使用秒杀专用容器工厂，与常规业务队列隔离，避免秒杀流量突发时拖慢其他业务。
 * 幂等由 activity_order_unique 唯一索引保证，消息重复投递安全；
 * 消费失败抛异常触发容器重试，重试耗尽转入死信队列由人工排查
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "petverse.mq", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SeckillOrderConsumer {

    private final SeckillOrderService seckillOrderService;

    private final ObjectMapper objectMapper;

    @RabbitListener(
            bindings = @QueueBinding(
                    value = @Queue(value = MqQueues.SECKILL_ORDER, durable = "true",
                            arguments = {
                                    @Argument(name = MqQueues.ARG_DEAD_LETTER_EXCHANGE,
                                            value = MqQueues.DEAD_LETTER_EXCHANGE),
                                    @Argument(name = MqQueues.ARG_DEAD_LETTER_ROUTING_KEY,
                                            value = MqQueues.SECKILL_ORDER)}),
                    exchange = @Exchange(value = MqTopics.SECKILL_ORDER,
                            type = ExchangeTypes.TOPIC, durable = "true"),
                    key = MqTopics.TAG_SECKILL_CREATE),
            containerFactory = SeckillMqConfig.SECKILL_LISTENER_FACTORY)
    public void onMessage(Message message) {
        SeckillOrderMessage msg;
        try {
            msg = objectMapper.readValue(MqMessages.body(message), SeckillOrderMessage.class);
        } catch (Exception e) {
            log.error("解析秒杀落单消息失败，msgId={}", MqMessages.messageId(message), e);
            return;
        }
        if (msg.getToken() == null || msg.getUserId() == null || msg.getActivityId() == null
                || msg.getActivityItemId() == null || msg.getProductId() == null) {
            log.error("秒杀落单消息字段缺失，msgId={}", MqMessages.messageId(message));
            return;
        }
        try {
            seckillOrderService.createOrderFromSeckill(msg);
        } catch (Exception e) {
            log.error("处理秒杀落单失败，token={}, userId={}, activityId={}, productId={}",
                    msg.getToken(), msg.getUserId(), msg.getActivityId(), msg.getProductId(), e);
            throw e;
        }
    }
}
