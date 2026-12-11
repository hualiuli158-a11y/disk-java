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
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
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
    void shouldSkipEventClaimedByAnotherInstanceAndMarkSentOnlyAfterBrokerConfirmAck() {
        OutboxEventEntity e1 = pendingEvent(1L, "ev-1", "blobs/aa/1");
        OutboxEventEntity e2 = pendingEvent(2L, "ev-2", "blobs/bb/2");

        when(outboxEventMapper.selectList(any())).thenReturn(List.of(e1, e2));
        when(outboxEventMapper.claimForDispatch(eq(1L), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(0);
        when(outboxEventMapper.claimForDispatch(eq(2L), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(1);
        doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(3);
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).convertAndSend(
                eq(StorageCleanupRabbitConfig.STORAGE_EXCHANGE),
                eq(StorageCleanupRabbitConfig.STORAGE_CLEANUP_ROUTING_KEY),
                anyString(),
                any(CorrelationData.class)
        );

        int sent = scheduler.relayPendingEvents();

        assertThat(sent).isEqualTo(1);
        ArgumentCaptor<OutboxEventEntity> captor = ArgumentCaptor.forClass(OutboxEventEntity.class);
        verify(outboxEventMapper).updateById(captor.capture());
        assertThat(captor.getValue().getId()).isEqualTo(2L);
        assertThat(captor.getValue().getStatus()).isEqualTo(OutboxEventEntity.STATUS_SENT);
    }

    @Test
    void shouldNotMarkSentWhenBrokerNacksOrMandatoryMessageIsReturned() {
        OutboxEventEntity nacked = pendingEvent(5L, "ev-nack", "blobs/cc/5");
        OutboxEventEntity unroutable = pendingEvent(6L, "ev-return", "blobs/dd/6");
        unroutable.setRetryCount(7); // 第 8 次失败将转入 FAILED

        when(outboxEventMapper.selectList(any())).thenReturn(List.of(nacked, unroutable));
        when(outboxEventMapper.claimForDispatch(eq(5L), any(), any())).thenReturn(1);
        when(outboxEventMapper.claimForDispatch(eq(6L), any(), any())).thenReturn(1);

        doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(3);
            if ("ev-nack".equals(cd.getId())) {
                cd.getFuture().complete(new CorrelationData.Confirm(false, "disk alarm on broker"));
            } else {
                cd.setReturned(new ReturnedMessage(
                        new Message(new byte[0], new MessageProperties()),
                        312, "NO_ROUTE", StorageCleanupRabbitConfig.STORAGE_EXCHANGE, "bad.key"));
                cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            }
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(), anyString(), any(CorrelationData.class));

        int sent = scheduler.relayPendingEvents();

        assertThat(sent).isZero();
        assertThat(nacked.getStatus()).isEqualTo(OutboxEventEntity.STATUS_PENDING);
        assertThat(nacked.getRetryCount()).isEqualTo(1);
        assertThat(unroutable.getStatus()).isEqualTo(OutboxEventEntity.STATUS_FAILED);
        assertThat(unroutable.getRetryCount()).isEqualTo(8);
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
