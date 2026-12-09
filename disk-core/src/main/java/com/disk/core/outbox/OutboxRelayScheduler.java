package com.disk.core.outbox;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.disk.core.entity.OutboxEventEntity;
import com.disk.core.mapper.OutboxEventMapper;
import com.disk.core.mq.StorageCleanupMessage;
import com.disk.core.mq.StorageCleanupRabbitConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 本地消息表定时中继器（Transactional Outbox Relay）：
 * 定期扫描 PENDING 状态事件并投递到 RabbitMQ，失败时按指数退避重试，超过最大重试次数标记为 FAILED 告警。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "disk.jobs", name = "outbox-relay-enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelayScheduler {

    private static final int MAX_RETRY_COUNT = 8;
    private static final long CLAIM_LEASE_SECONDS = 60L;

    private final OutboxEventMapper outboxEventMapper;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;

    @Scheduled(fixedDelayString = "${disk.jobs.outbox-relay-delay-ms:5000}")
    public int relayPendingEvents() {
        LocalDateTime now = LocalDateTime.now();
        List<OutboxEventEntity> pending = outboxEventMapper.selectList(
                new LambdaQueryWrapper<OutboxEventEntity>()
                        .eq(OutboxEventEntity::getStatus, OutboxEventEntity.STATUS_PENDING)
                        .le(OutboxEventEntity::getNextRetryAt, now)
                        .orderByAsc(OutboxEventEntity::getId)
                        .last("LIMIT 100")
        );

        LocalDateTime leaseUntil = now.plusSeconds(CLAIM_LEASE_SECONDS);
        int sentCount = 0;
        for (OutboxEventEntity event : pending) {
            // 多实例部署下通过数据库原子条件更新抢占租约，抢占失败说明已被其他节点领走
            int claimed = outboxEventMapper.claimForDispatch(event.getId(), now, leaseUntil);
            if (claimed == 0) {
                continue;
            }
            try {
                dispatchEvent(event);
                event.setStatus(OutboxEventEntity.STATUS_SENT);
                event.setLastError(null);
                event.setUpdatedAt(LocalDateTime.now());
                outboxEventMapper.updateById(event);
                sentCount++;
            } catch (Exception ex) {
                handleDispatchFailure(event, ex);
            }
        }
        return sentCount;
    }

    private void dispatchEvent(OutboxEventEntity event) throws Exception {
        if (!OutboxEventEntity.TYPE_DELETE_STORAGE_OBJECT.equals(event.getEventType())) {
            throw new IllegalArgumentException("Unsupported outbox event type: " + event.getEventType());
        }
        JsonNode node = objectMapper.readTree(event.getPayload());
        StorageCleanupMessage msg = new StorageCleanupMessage(
                event.getEventId(),
                node.path("storageKey").asText(),
                node.path("reason").asText("")
        );
        String body = objectMapper.writeValueAsString(msg);
        rabbitTemplate.convertAndSend(
                StorageCleanupRabbitConfig.STORAGE_EXCHANGE,
                StorageCleanupRabbitConfig.STORAGE_CLEANUP_ROUTING_KEY,
                body
        );
    }

    private void handleDispatchFailure(OutboxEventEntity event, Exception ex) {
        int nextRetry = (event.getRetryCount() == null ? 0 : event.getRetryCount()) + 1;
        event.setRetryCount(nextRetry);
        String msg = ex.getMessage();
        event.setLastError(msg != null && msg.length() > 500 ? msg.substring(0, 500) : msg);
        event.setUpdatedAt(LocalDateTime.now());

        if (nextRetry >= MAX_RETRY_COUNT) {
            event.setStatus(OutboxEventEntity.STATUS_FAILED);
            log.error("Outbox event {} reached max retries ({}) and marked FAILED", event.getEventId(), MAX_RETRY_COUNT, ex);
        } else {
            long backoffSeconds = Math.min(3600L, 5L * (1L << Math.min(nextRetry, 10)));
            event.setNextRetryAt(LocalDateTime.now().plusSeconds(backoffSeconds));
            log.warn("Outbox event {} dispatch failed (retry {}), next attempt in {}s: {}",
                    event.getEventId(), nextRetry, backoffSeconds, ex.getMessage());
        }
        outboxEventMapper.updateById(event);
    }
}
