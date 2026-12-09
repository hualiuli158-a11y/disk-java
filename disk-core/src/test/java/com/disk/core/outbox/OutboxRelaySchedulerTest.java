package com.disk.core.outbox;

import com.disk.core.entity.OutboxEventEntity;
import com.disk.core.mapper.OutboxEventMapper;
import com.disk.core.mq.StorageCleanupRabbitConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OutboxRelaySchedulerTest {

    @Mock private OutboxEventMapper outboxEventMapper;
    @Mock private RabbitTemplate rabbitTemplate;

    private OutboxRelayScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new OutboxRelayScheduler(outboxEventMapper, rabbitTemplate, new ObjectMapper());
    }

    @Test
    void shouldSkipEventClaimedByAnotherInstanceAndDispatchClaimedEvent() {
        OutboxEventEntity e1 = pendingEvent(1L, "ev-1", "blobs/aa/1");
        OutboxEventEntity e2 = pendingEvent(2L, "ev-2", "blobs/bb/2");

        when(outboxEventMapper.selectList(any())).thenReturn(List.of(e1, e2));
        when(outboxEventMapper.claimForDispatch(eq(1L), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(0); // 已被其他实例抢占
        when(outboxEventMapper.claimForDispatch(eq(2L), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(1);

        int sent = scheduler.relayPendingEvents();

        assertThat(sent).isEqualTo(1);
        verify(rabbitTemplate).convertAndSend(
                eq(StorageCleanupRabbitConfig.STORAGE_EXCHANGE),
                eq(StorageCleanupRabbitConfig.STORAGE_CLEANUP_ROUTING_KEY),
                anyString()
        );
        ArgumentCaptor<OutboxEventEntity> captor = ArgumentCaptor.forClass(OutboxEventEntity.class);
        verify(outboxEventMapper).updateById(captor.capture());
        assertThat(captor.getValue().getId()).isEqualTo(2L);
        assertThat(captor.getValue().getStatus()).isEqualTo(OutboxEventEntity.STATUS_SENT);
    }

    @Test
    void shouldScheduleExponentialBackoffAndEventuallyMarkFailed() {
        OutboxEventEntity e = pendingEvent(9L, "ev-fail", "blobs/ff/9");
        e.setRetryCount(7); // 第 8 次失败将标记 FAILED

        when(outboxEventMapper.selectList(any())).thenReturn(List.of(e));
        when(outboxEventMapper.claimForDispatch(eq(9L), any(), any())).thenReturn(1);
        doThrow(new AmqpException("Broker unreachable"))
                .when(rabbitTemplate).convertAndSend(anyString(), anyString(), anyString());

        int sent = scheduler.relayPendingEvents();

        assertThat(sent).isZero();
        assertThat(e.getStatus()).isEqualTo(OutboxEventEntity.STATUS_FAILED);
        assertThat(e.getRetryCount()).isEqualTo(8);
        verify(outboxEventMapper).updateById(e);
    }

    private OutboxEventEntity pendingEvent(long id, String eventId, String storageKey) {
        OutboxEventEntity e = new OutboxEventEntity();
        e.setId(id);
        e.setEventId(eventId);
        e.setEventType(OutboxEventEntity.TYPE_DELETE_STORAGE_OBJECT);
        e.setPayload("{\"storageKey\":\"" + storageKey + "\",\"reason\":\"test\"}");
        e.setStatus(OutboxEventEntity.STATUS_PENDING);
        e.setRetryCount(0);
        e.setNextRetryAt(LocalDateTime.now().minusSeconds(1));
        return e;
    }
}
