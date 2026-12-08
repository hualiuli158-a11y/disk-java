package com.disk.core.mq;

import com.disk.storage.ObjectStorageClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StorageCleanupConsumerTest {

    @Mock private ObjectStorageClient storageClient;
    @Mock private StringRedisTemplate redisTemplate;
    @Mock private ValueOperations<String, String> valueOperations;

    private StorageCleanupConsumer consumer;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        consumer = new StorageCleanupConsumer(storageClient, redisTemplate, objectMapper);
    }

    @Test
    void shouldConsumeIdempotentlyWhenDuplicateMessageArrives() throws Exception {
        String payload = objectMapper.writeValueAsString(
                new StorageCleanupMessage("evt-1", "blobs/aa/file1", "trash_permanent_delete:1"));

        // 第一次 SET NX 成功，第二次重复投递 SET NX 返回 false
        when(valueOperations.setIfAbsent(anyString(), anyString(), any())).thenReturn(true, false);

        consumer.onCleanupMessage(payload);
        consumer.onCleanupMessage(payload);

        verify(storageClient, times(1)).delete("blobs/aa/file1");
    }

    @Test
    void shouldReleaseIdempotencyKeyAndRejectToDlqWhenStorageDeleteFails() throws Exception {
        String payload = objectMapper.writeValueAsString(
                new StorageCleanupMessage("evt-2", "blobs/bb/file2", "orphan_sweep"));

        when(valueOperations.setIfAbsent(anyString(), anyString(), any())).thenReturn(true);
        doThrow(new IOException("gRPC UNAVAILABLE")).when(storageClient).delete("blobs/bb/file2");

        assertThatThrownBy(() -> consumer.onCleanupMessage(payload))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);

        verify(redisTemplate).delete("disk:mq:consumed:cleanup:evt-2");
    }
}
