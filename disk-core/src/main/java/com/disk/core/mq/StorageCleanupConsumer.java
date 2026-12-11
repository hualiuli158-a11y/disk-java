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
 * 物理对象清理消费者（两阶段租约幂等）：
 * 1. 执行前通过 SET NX 写入短租约状态 PROCESSING（60s），避免进程在 gRPC 调用中途崩溃（kill -9）导致 24h 幂等盲区；
 * 2. 调用 C++ gRPC ObjectStorageClient.delete(storageKey) 成功后，升级状态为 DONE（24h）；
 * 3. 若 RPC 抛异常，立即释放幂等键并路由至死信队列（DLQ），由 StorageCleanupDlqReplayJob 定时退避重放。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StorageCleanupConsumer {

    private static final String IDEMPOTENCY_KEY_PREFIX = "disk:mq:consumed:cleanup:";
    private static final String STATE_PROCESSING = "PROCESSING";
    private static final String STATE_DONE = "DONE";
    private static final Duration PROCESSING_LEASE_TTL = Duration.ofSeconds(60);
    private static final Duration DONE_IDEMPOTENCY_TTL = Duration.ofHours(24);

    private final ObjectStorageClient storageClient;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @RabbitListener(queues = StorageCleanupRabbitConfig.STORAGE_CLEANUP_QUEUE)
    public void onCleanupMessage(String rawJson) {
        StorageCleanupMessage msg;
        try {
            msg = objectMapper.readValue(rawJson, StorageCleanupMessage.class);
        } catch (Exception e) {
            log.error("Malformed storage cleanup message, routing to DLQ: {}", rawJson, e);
            throw new AmqpRejectAndDontRequeueException("Malformed payload", e);
        }

        if (msg.eventId() == null || msg.eventId().isBlank() || msg.storageKey() == null || msg.storageKey().isBlank()) {
            throw new AmqpRejectAndDontRequeueException("Missing eventId or storageKey");
        }

        String idempotencyKey = IDEMPOTENCY_KEY_PREFIX + msg.eventId();
        if (!acquireProcessingLease(idempotencyKey, msg)) {
            return;
        }

        try {
            storageClient.delete(msg.storageKey());
            markConsumedDone(idempotencyKey);
            log.info("Deleted physical object via MQ: eventId={}, key={}, reason={}",
                    msg.eventId(), msg.storageKey(), msg.reason());
        } catch (Exception ex) {
            releaseIdempotencyMark(idempotencyKey);
            log.error("Failed to delete physical object key={}, eventId={}", msg.storageKey(), msg.eventId(), ex);
            throw new AmqpRejectAndDontRequeueException("Storage delete failed, routing to DLQ", ex);
        }
    }

    private boolean acquireProcessingLease(String key, StorageCleanupMessage msg) {
        try {
            var ops = redisTemplate.opsForValue();
            Boolean acquired = ops.setIfAbsent(key, STATE_PROCESSING, PROCESSING_LEASE_TTL);
            if (Boolean.TRUE.equals(acquired)) {
                return true;
            }
            String existing = ops.get(key);
            if (STATE_PROCESSING.equals(existing)) {
                // 另一消费者正在执行或前序节点刚崩溃尚未过 60s 租约，抛运行时异常触发本地重试而非静默吞消息
                throw new IllegalStateException("Storage cleanup currently PROCESSING for eventId=" + msg.eventId());
            }
            log.info("Duplicate completed storage cleanup event ignored: eventId={}, key={}",
                    msg.eventId(), msg.storageKey());
            return false;
        } catch (IllegalStateException busy) {
            throw busy;
        } catch (Exception e) {
            log.warn("Redis idempotency check unavailable, proceeding because Delete RPC is idempotent: {}", e.getMessage());
            return true;
        }
    }

    private void markConsumedDone(String key) {
        try {
            redisTemplate.opsForValue().set(key, STATE_DONE, DONE_IDEMPOTENCY_TTL);
        } catch (Exception e) {
            log.warn("Failed to upgrade idempotency state to DONE for key={}: {}", key, e.getMessage());
        }
    }

    private void releaseIdempotencyMark(String key) {
        try {
            redisTemplate.delete(key);
        } catch (Exception ignored) {
        }
    }
}
