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
import static org.mockito.ArgumentMatchers.eq;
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

        // 第一次 SET NX (PROCESSING) 成功并在删除后升级为 DONE，第二次重复投递读取到 DONE 自动跳过
        when(valueOperations.setIfAbsent(anyString(), eq("PROCESSING"), any())).thenReturn(true, false);
        when(valueOperations.get("disk:mq:consumed:cleanup:evt-1")).thenReturn("DONE");

        consumer.onCleanupMessage(payload);
        consumer.onCleanupMessage(payload);

        verify(storageClient, times(1)).delete("blobs/aa/file1");
        verify(valueOperations).set(eq("disk:mq:consumed:cleanup:evt-1"), eq("DONE"), any());
    }

    @Test
    void shouldThrowRetryableExceptionInsteadOfSkippingWhenAnotherWorkerIsStillProcessing() throws Exception {
        String payload = objectMapper.writeValueAsString(
                new StorageCleanupMessage("evt-inflight", "blobs/aa/inflight", "trash_permanent_delete:9"));

        when(valueOperations.setIfAbsent(anyString(), eq("PROCESSING"), any())).thenReturn(false);
        when(valueOperations.get("disk:mq:consumed:cleanup:evt-inflight")).thenReturn("PROCESSING");

        assertThatThrownBy(() -> consumer.onCleanupMessage(payload))
                .isInstanceOf(IllegalStateException.class);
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
