package com.disk.core.mq;

/**
 * 通过 RabbitMQ 传递的物理对象清理事件消息体。
 */
public record StorageCleanupMessage(String eventId, String storageKey, String reason) {
}
