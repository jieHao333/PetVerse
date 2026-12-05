package com.my.petverse.shop.config;

import com.my.petverse.common.mq.RabbitMqConfig;
import lombok.extern.slf4j.Slf4j;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.retry.RejectAndDontRequeueRecoverer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 秒杀专用 RabbitMQ 监听容器工厂
 * <p>
 * 与常规 {@link RabbitMqConfig#LISTENER_FACTORY} 隔离：秒杀流量突发时积压只影响秒杀队列，
 * 不会拖慢订单超时、索引维护等常规业务。
 * <p>
 * 并发度受 HikariCP 连接池（每服务 20 连接）约束，
 * 并发消费者数不可超过连接池上限，否则线程会排队等待数据库连接。
 */
@Slf4j
@Configuration
public class SeckillMqConfig {

    /** 秒杀容器工厂名 */
    public static final String SECKILL_LISTENER_FACTORY = "mqSeckillListenerContainerFactory";

    /** 初始并发消费者数 */
    @Value("${petverse.seckill.consumer-concurrency:8}")
    private int concurrency;

    /** 最大并发消费者数（需小于 HikariCP maximum-pool-size=20） */
    @Value("${petverse.seckill.consumer-max-concurrency:16}")
    private int maxConcurrency;

    /** 单消费者预取消息数 */
    @Value("${petverse.seckill.consumer-prefetch:20}")
    private int prefetch;

    @Bean(SECKILL_LISTENER_FACTORY)
    public SimpleRabbitListenerContainerFactory mqSeckillListenerContainerFactory(
            SimpleRabbitListenerContainerFactoryConfigurer configurer, ConnectionFactory connectionFactory) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        factory.setConcurrentConsumers(concurrency);
        factory.setMaxConcurrentConsumers(maxConcurrency);
        factory.setPrefetchCount(prefetch);
        factory.setDefaultRequeueRejected(false);
        factory.setMissingQueuesFatal(false);
        // 秒杀落单幂等由 activity_order_unique 唯一索引保证，重试安全
        factory.setAdviceChain(retryAdvice());
        return factory;
    }

    /** 本地重试：1s 起、2 倍递增、上限 5s 退避，耗尽后转入死信队列 */
    private MethodInterceptor retryAdvice() {
        return RetryInterceptorBuilder.stateless()
                .maxAttempts(RabbitMqConfig.DEFAULT_MAX_ATTEMPTS)
                .backOffOptions(1000L, 2.0, 5000L)
                .recoverer(new RejectAndDontRequeueRecoverer())
                .build();
    }
}
