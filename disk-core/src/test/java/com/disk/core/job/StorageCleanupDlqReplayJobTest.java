package com.disk.core.job;

import com.disk.common.concurrency.RedisDistributedLock;
import com.disk.core.mq.StorageCleanupRabbitConfig;
import com.disk.core.observability.DiskMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StorageCleanupDlqReplayJobTest {

    @Mock private RabbitTemplate rabbitTemplate;
    @Mock private RedisDistributedLock distributedLock;

    private SimpleMeterRegistry meterRegistry;
    private StorageCleanupDlqReplayJob replayJob;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        replayJob = new StorageCleanupDlqReplayJob(rabbitTemplate, distributedLock, new DiskMetrics(meterRegistry));
    }

    @Test
    void shouldReplayDeadLettersBelowMaxAttemptsAndRecordAlertWhenExhausted() {
        when(distributedLock.tryLock(any(), any())).thenReturn(Optional.of("lock-1"));

        Message retryable = new Message("{\"eventId\":\"e1\"}".getBytes(StandardCharsets.UTF_8), new MessageProperties());
        MessageProperties exhaustedProps = new MessageProperties();
        exhaustedProps.setHeader(StorageCleanupDlqReplayJob.HEADER_DLQ_REPLAY_COUNT, 5);
        Message exhausted = new Message("{\"eventId\":\"e2\"}".getBytes(StandardCharsets.UTF_8), exhaustedProps);

        when(rabbitTemplate.receive(eq(StorageCleanupRabbitConfig.STORAGE_DLQ), eq(200L)))
                .thenReturn(retryable, exhausted, null);

        int replayed = replayJob.replayDeadLetters();

        assertThat(replayed).isEqualTo(1);
        assertThat((Integer) retryable.getMessageProperties().getHeaders()
                .get(StorageCleanupDlqReplayJob.HEADER_DLQ_REPLAY_COUNT)).isEqualTo(1);
        verify(rabbitTemplate, times(1)).send(
                eq(StorageCleanupRabbitConfig.STORAGE_EXCHANGE),
                eq(StorageCleanupRabbitConfig.STORAGE_CLEANUP_ROUTING_KEY),
                eq(retryable)
        );
        assertThat(meterRegistry.counter("disk_storage_cleanup_dlq_exhausted_total").count()).isEqualTo(1.0);
        verify(distributedLock).unlock(any(), eq("lock-1"));
    }
}
