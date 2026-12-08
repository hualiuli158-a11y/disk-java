package com.disk.core.mq;

import com.disk.storage.ObjectStorageClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 物理对象清理消费者：
 * 1. 基于 Redis SET NX (eventId) 保证消费幂等，防止 MQ 重复投递导致无效 RPC
 * 2. 调用 C++ gRPC ObjectStorageClient.delete(storageKey)
 * 3. 若 RPC 失败，释放幂等键并抛出异常交由 RabbitMQ 重试机制/死信队列（DLQ）处理
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StorageCleanupConsumer {

    private static final String IDEMPOTENCY_KEY_PREFIX = "disk:mq:consumed:cleanup:";
    private static final Duration IDEMPOTENCY_TTL = Duration.ofHours(24);

    private final ObjectStorageClient storageClient;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @RabbitListener(queues = StorageCleanupRabbitConfig.STORAGE_CLEANUP_QUEUE)
    public void onCleanupMessage(String rawJson) {
        StorageCleanupMessage msg;
        try {
            msg = objectMapper.readValue(rawJson, StorageCleanupMessage.class);
        } catch (Exception e) {
            // 畸形消息直接拒绝不重入队，路由至死信队列等待排查
            log.error("Malformed storage cleanup message, routing to DLQ: {}", rawJson, e);
            throw new AmqpRejectAndDontRequeueException("Malformed payload", e);
        }

        if (msg.eventId() == null || msg.eventId().isBlank() || msg.storageKey() == null || msg.storageKey().isBlank()) {
            throw new AmqpRejectAndDontRequeueException("Missing eventId or storageKey");
        }

        String idempotencyKey = IDEMPOTENCY_KEY_PREFIX + msg.eventId();
        boolean acquired = acquireIdempotencyMark(idempotencyKey);
        if (!acquired) {
            log.info("Duplicate storage cleanup event ignored: eventId={}, key={}", msg.eventId(), msg.storageKey());
            return;
        }

        try {
            storageClient.delete(msg.storageKey());
            log.info("Deleted physical object via MQ: eventId={}, key={}, reason={}",
                    msg.eventId(), msg.storageKey(), msg.reason());
        } catch (Exception ex) {
            // 删除失败必须释放幂等键，确保重试或死信重放时能够再次执行
            releaseIdempotencyMark(idempotencyKey);
            log.error("Failed to delete physical object key={}, eventId={}", msg.storageKey(), msg.eventId(), ex);
            throw new AmqpRejectAndDontRequeueException("Storage delete failed, routing to DLQ", ex);
        }
    }

    private boolean acquireIdempotencyMark(String key) {
        try {
            Boolean set = redisTemplate.opsForValue().setIfAbsent(key, "1", IDEMPOTENCY_TTL);
            return Boolean.TRUE.equals(set);
        } catch (Exception e) {
            // Redis 抖动时放行（C++ storage.Delete 本身幂等）
            log.warn("Redis idempotency check unavailable, proceeding because Delete RPC is idempotent: {}", e.getMessage());
            return true;
        }
    }

    private void releaseIdempotencyMark(String key) {
        try {
            redisTemplate.delete(key);
        } catch (Exception ignored) {
        }
    }
}
