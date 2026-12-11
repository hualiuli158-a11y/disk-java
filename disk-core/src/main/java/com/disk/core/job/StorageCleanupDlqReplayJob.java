package com.disk.core.job;

import com.disk.common.concurrency.RedisDistributedLock;
import com.disk.core.mq.StorageCleanupRabbitConfig;
import com.disk.core.observability.DiskMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

/**
 * 死信队列（DLQ）定时自愈重放任务：
 * 当底层 C++ 存储节点短暂重启或网络抖动导致消息耗尽实时重试落入 DLQ 后，
 * 定期定量将死信重放回主清理队列（最多重放 5 次），超过上限记录 Prometheus 告警指标并落盘告警日志。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "disk.jobs", name = "dlq-replay-enabled", havingValue = "true", matchIfMissing = true)
public class StorageCleanupDlqReplayJob {

    public static final String HEADER_DLQ_REPLAY_COUNT = "x-dlq-replay-count";
    public static final int MAX_DLQ_REPLAY_ATTEMPTS = 5;
    private static final int BATCH_LIMIT = 50;
    private static final String LOCK_KEY = "disk:job:lock:dlq_replay";
    private static final Duration LOCK_TTL = Duration.ofMinutes(2);

    private final RabbitTemplate rabbitTemplate;
    private final RedisDistributedLock distributedLock;
    private final DiskMetrics diskMetrics;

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
        int replayed = 0;
        for (int i = 0; i < BATCH_LIMIT; i++) {
            Message deadMsg = rabbitTemplate.receive(StorageCleanupRabbitConfig.STORAGE_DLQ, 200);
            if (deadMsg == null) {
                break;
            }
            MessageProperties props = deadMsg.getMessageProperties();
            int prevCount = extractReplayCount(props);
            if (prevCount >= MAX_DLQ_REPLAY_ATTEMPTS) {
                diskMetrics.recordDlqExhausted();
                log.error("Storage cleanup message exhausted max DLQ replays ({}), payload={}",
                        MAX_DLQ_REPLAY_ATTEMPTS, new String(deadMsg.getBody(), StandardCharsets.UTF_8));
                continue;
            }
            props.setHeader(HEADER_DLQ_REPLAY_COUNT, prevCount + 1);
            rabbitTemplate.send(
                    StorageCleanupRabbitConfig.STORAGE_EXCHANGE,
                    StorageCleanupRabbitConfig.STORAGE_CLEANUP_ROUTING_KEY,
                    deadMsg
            );
            replayed++;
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
