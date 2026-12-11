package com.disk.core.job;

import com.disk.common.concurrency.RedisDistributedLock;
import com.disk.core.mq.StorageCleanupRabbitConfig;
import com.disk.core.observability.DiskMetrics;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.support.DefaultMessagePropertiesConverter;
import org.springframework.amqp.rabbit.support.MessagePropertiesConverter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 死信队列（DLQ）定时自愈重放任务（手动 Ack + Publisher Confirm 闭环）：
 * 1. 使用 channel.basicGet(DLQ, false) 非自动确认拉取死信，避免拉取即删导致进程崩溃或重投失败时丢消息；
 * 2. 重新投递至主交换机时等待 Broker Correlated Confirm ACK 且未被 mandatory 退回；
 * 3. 仅在主队列确认落盘（或超过 5 次上限完成告警记录）后才对 DLQ 执行 basicAck；失败则 basicNack(requeue=true) 原路退回 DLQ。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "disk.jobs", name = "dlq-replay-enabled", havingValue = "true", matchIfMissing = true)
public class StorageCleanupDlqReplayJob {

    public static final String HEADER_DLQ_REPLAY_COUNT = "x-dlq-replay-count";
    public static final int MAX_DLQ_REPLAY_ATTEMPTS = 5;
    private static final int BATCH_LIMIT = 50;
    private static final long CONFIRM_TIMEOUT_SECONDS = 5L;
    private static final String LOCK_KEY = "disk:job:lock:dlq_replay";
    private static final Duration LOCK_TTL = Duration.ofMinutes(2);

    private final RabbitTemplate rabbitTemplate;
    private final RedisDistributedLock distributedLock;
    private final DiskMetrics diskMetrics;
    private final MessagePropertiesConverter propertiesConverter = new DefaultMessagePropertiesConverter();

    @Scheduled(fixedDelayString = "${disk.jobs.dlq-replay-delay-ms:300000}")
    public int replayDeadLetters() {
        Optional<String> token = distributedLock.tryLock(LOCK_KEY, LOCK_TTL);
        if (token.isEmpty()) {
            return 0;
        }
        try {
            return drainBatch();
        } finally {
            distributedLock.unlock(LOCK_KEY, token.get());
        }
    }

    int drainBatch() {
        Integer result = rabbitTemplate.execute(this::drainOnChannel);
        return result != null ? result : 0;
    }

    int drainOnChannel(Channel channel) throws Exception {
        int replayed = 0;
        for (int i = 0; i < BATCH_LIMIT; i++) {
            GetResponse response = channel.basicGet(StorageCleanupRabbitConfig.STORAGE_DLQ, false);
            if (response == null) {
                break;
            }
            long deliveryTag = response.getEnvelope().getDeliveryTag();
            try {
                MessageProperties props = propertiesConverter.toMessageProperties(
                        response.getProps(), response.getEnvelope(), StandardCharsets.UTF_8.name());
                int prevCount = extractReplayCount(props);
                if (prevCount >= MAX_DLQ_REPLAY_ATTEMPTS) {
                    diskMetrics.recordDlqExhausted();
                    log.error("Storage cleanup message exhausted max DLQ replays ({}), payload={}",
                            MAX_DLQ_REPLAY_ATTEMPTS, new String(response.getBody(), StandardCharsets.UTF_8));
                    channel.basicAck(deliveryTag, false);
                    continue;
                }

                props.setHeader(HEADER_DLQ_REPLAY_COUNT, prevCount + 1);
                Message replayedMsg = new Message(response.getBody(), props);
                CorrelationData cd = new CorrelationData("dlq-replay-" + UUID.randomUUID());
                rabbitTemplate.send(
                        StorageCleanupRabbitConfig.STORAGE_EXCHANGE,
                        StorageCleanupRabbitConfig.STORAGE_CLEANUP_ROUTING_KEY,
                        replayedMsg,
                        cd
                );

                CorrelationData.Confirm confirm = cd.getFuture().get(CONFIRM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (confirm == null || !confirm.isAck() || cd.getReturned() != null) {
                    String err = (cd.getReturned() != null)
                            ? "returned: " + cd.getReturned().getReplyText()
                            : (confirm != null ? confirm.getReason() : "null confirm");
                    throw new IllegalStateException("DLQ replay publish not confirmed: " + err);
                }

                // 主队列已由 Broker Confirm 确认接收，安全 ACK 移除 DLQ 中的死信
                channel.basicAck(deliveryTag, false);
                replayed++;
            } catch (Exception ex) {
                log.warn("DLQ replay failed for deliveryTag={}, requeuing to DLQ: {}", deliveryTag, ex.getMessage());
                channel.basicNack(deliveryTag, false, true);
                break;
            }
        }
        if (replayed > 0) {
            log.info("Replayed {} dead-letter storage cleanup messages back to primary queue", replayed);
        }
        return replayed;
    }

    private int extractReplayCount(MessageProperties props) {
        if (props == null || props.getHeaders() == null) {
            return 0;
        }
        Object raw = props.getHeaders().get(HEADER_DLQ_REPLAY_COUNT);
        if (raw instanceof Number n) {
            return n.intValue();
        }
        if (raw != null) {
            try {
                return Integer.parseInt(raw.toString());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }
}
