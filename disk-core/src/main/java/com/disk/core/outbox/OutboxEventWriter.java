package com.disk.core.outbox;

import com.disk.core.entity.OutboxEventEntity;
import com.disk.core.mapper.OutboxEventMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * 本地消息表写入器：必须在业务 MySQL 事务内调用，确保业务变更与事件落库同生共死（原子提交）。
 */
@Component
@RequiredArgsConstructor
public class OutboxEventWriter {

    private final OutboxEventMapper outboxEventMapper;
    private final ObjectMapper objectMapper;

    public OutboxEventEntity enqueueStorageDelete(String storageKey, String reason) {
        LocalDateTime now = LocalDateTime.now();
        OutboxEventEntity event = new OutboxEventEntity();
        event.setEventId(UUID.randomUUID().toString());
        event.setEventType(OutboxEventEntity.TYPE_DELETE_STORAGE_OBJECT);
        event.setPayload(serializePayload(storageKey, reason));
        event.setStatus(OutboxEventEntity.STATUS_PENDING);
        event.setRetryCount(0);
        event.setNextRetryAt(now);
        event.setCreatedAt(now);
        event.setUpdatedAt(now);
        outboxEventMapper.insert(event);
        return event;
    }

    private String serializePayload(String storageKey, String reason) {
        try {
            return objectMapper.writeValueAsString(Map.of(
                    "storageKey", storageKey,
                    "reason", reason == null ? "" : reason
            ));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize outbox payload", e);
        }
    }
}
