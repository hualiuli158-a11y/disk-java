package com.disk.core.job;

import com.disk.common.concurrency.RedisDistributedLock;
import com.disk.core.mq.StorageCleanupRabbitConfig;
import com.disk.core.observability.DiskMetrics;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Envelope;
import com.rabbitmq.client.GetResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.ChannelCallback;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StorageCleanupDlqReplayJobTest {

    @Mock private RabbitTemplate rabbitTemplate;
    @Mock private RedisDistributedLock distributedLock;
    @Mock private Channel channel;

    private SimpleMeterRegistry meterRegistry;
    private StorageCleanupDlqReplayJob replayJob;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        replayJob = new StorageCleanupDlqReplayJob(rabbitTemplate, distributedLock, new DiskMetrics(meterRegistry));

        when(rabbitTemplate.execute(any())).thenAnswer(inv -> {
            ChannelCallback<?> cb = inv.getArgument(0);
            return cb.doInRabbit(channel);
        });
    }

    @Test
    void shouldManualAckOnlyAfterBrokerConfirmAndRecordAlertWhenExhausted() throws Exception {
        when(distributedLock.tryLock(any(), any())).thenReturn(Optional.of("lock-1"));

        GetResponse retryableResp = new GetResponse(
                new Envelope(101L, false, "dlx", "dlq"),
                new AMQP.BasicProperties.Builder().headers(Map.of()).build(),
                "{\"eventId\":\"e1\"}".getBytes(StandardCharsets.UTF_8),
                1
        );
        GetResponse exhaustedResp = new GetResponse(
                new Envelope(102L, false, "dlx", "dlq"),
                new AMQP.BasicProperties.Builder()
                        .headers(Map.of(StorageCleanupDlqReplayJob.HEADER_DLQ_REPLAY_COUNT, 5))
                        .build(),
                "{\"eventId\":\"e2\"}".getBytes(StandardCharsets.UTF_8),
                0
        );

        when(channel.basicGet(StorageCleanupRabbitConfig.STORAGE_DLQ, false))
                .thenReturn(retryableResp, exhaustedResp, null);

        doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(3);
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).send(
                eq(StorageCleanupRabbitConfig.STORAGE_EXCHANGE),
                eq(StorageCleanupRabbitConfig.STORAGE_CLEANUP_ROUTING_KEY),
                any(Message.class),
                any(CorrelationData.class)
        );

        int replayed = replayJob.replayDeadLetters();

        assertThat(replayed).isEqualTo(1);
        verify(channel).basicAck(101L, false);
        verify(channel).basicAck(102L, false);
        assertThat(meterRegistry.counter("disk_storage_cleanup_dlq_exhausted_total").count()).isEqualTo(1.0);
        verify(distributedLock).unlock(any(), eq("lock-1"));
    }

    @Test
    void shouldNackAndRequeueToDlqWhenBrokerNacksReplayPublish() throws Exception {
        when(distributedLock.tryLock(any(), any())).thenReturn(Optional.of("lock-2"));

        GetResponse resp = new GetResponse(
                new Envelope(201L, false, "dlx", "dlq"),
                new AMQP.BasicProperties.Builder().headers(Map.of()).build(),
                "{\"eventId\":\"e3\"}".getBytes(StandardCharsets.UTF_8),
                0
        );
        when(channel.basicGet(StorageCleanupRabbitConfig.STORAGE_DLQ, false))
                .thenReturn(resp);

        doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(3);
            cd.getFuture().complete(new CorrelationData.Confirm(false, "broker busy"));
            return null;
        }).when(rabbitTemplate).send(any(), any(), any(Message.class), any(CorrelationData.class));

        int replayed = replayJob.replayDeadLetters();

        assertThat(replayed).isZero();
        // 发送未被确认，绝不能 basicAck 丢弃死信，必须 basicNack(requeue=true) 退回 DLQ！
        verify(channel, never()).basicAck(201L, false);
        verify(channel).basicNack(201L, false, true);
    }
}
