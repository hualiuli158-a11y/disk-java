package com.disk.core.mq;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 队列与死信队列（DLQ）拓扑配置：
 * disk.storage.exchange -> disk.storage.cleanup.queue -> (消费失败/拒绝) -> disk.storage.dlx -> disk.storage.cleanup.dlq
 */
@Configuration
public class StorageCleanupRabbitConfig {

    public static final String STORAGE_EXCHANGE = "disk.storage.exchange";
    public static final String STORAGE_CLEANUP_QUEUE = "disk.storage.cleanup.queue";
    public static final String STORAGE_CLEANUP_ROUTING_KEY = "storage.cleanup";

    public static final String STORAGE_DLX = "disk.storage.dlx";
    public static final String STORAGE_DLQ = "disk.storage.cleanup.dlq";
    public static final String STORAGE_DLQ_ROUTING_KEY = "storage.cleanup.dlq";

    @Bean
    public DirectExchange storageExchange() {
        return new DirectExchange(STORAGE_EXCHANGE, true, false);
    }

    @Bean
    public DirectExchange storageDeadLetterExchange() {
        return new DirectExchange(STORAGE_DLX, true, false);
    }

    @Bean
    public Queue storageCleanupQueue() {
        return QueueBuilder.durable(STORAGE_CLEANUP_QUEUE)
                .deadLetterExchange(STORAGE_DLX)
                .deadLetterRoutingKey(STORAGE_DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Queue storageCleanupDeadLetterQueue() {
        return QueueBuilder.durable(STORAGE_DLQ).build();
    }

    @Bean
    public Binding storageCleanupBinding() {
        return BindingBuilder.bind(storageCleanupQueue())
                .to(storageExchange())
                .with(STORAGE_CLEANUP_ROUTING_KEY);
    }

    @Bean
    public Binding storageDeadLetterBinding() {
        return BindingBuilder.bind(storageCleanupDeadLetterQueue())
                .to(storageDeadLetterExchange())
                .with(STORAGE_DLQ_ROUTING_KEY);
    }
}
