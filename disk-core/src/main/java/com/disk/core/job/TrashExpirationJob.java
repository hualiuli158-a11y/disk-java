package com.disk.core.job;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.disk.core.entity.TrashEntryEntity;
import com.disk.core.mapper.TrashEntryMapper;
import com.disk.core.service.TrashService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 回收站过期自动清理任务：
 * 集群多实例部署时通过 Redis SET NX 抢占分布式锁，确保同一周期只有一个节点执行扫描。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TrashExpirationJob {

    private static final String LOCK_KEY = "disk:job:lock:trash_expire";
    private static final Duration LOCK_TTL = Duration.ofMinutes(5);

    private final TrashEntryMapper trashEntryMapper;
    private final TrashService trashService;
    private final StringRedisTemplate redisTemplate;

    @Scheduled(cron = "${disk.jobs.trash-expire-cron:0 0/10 * * * ?}")
    public int sweepExpiredTrash() {
        if (!tryAcquireClusterLock()) {
            return 0;
        }
        try {
            List<TrashEntryEntity> expired = trashEntryMapper.selectList(
                    new LambdaQueryWrapper<TrashEntryEntity>()
                            .le(TrashEntryEntity::getExpiresAt, LocalDateTime.now())
                            .orderByAsc(TrashEntryEntity::getExpiresAt)
                            .last("LIMIT 200")
            );
            int cleaned = 0;
            for (TrashEntryEntity entry : expired) {
                try {
                    trashService.permanentlyDelete(entry.getUserId(), entry.getId());
                    cleaned++;
                } catch (Exception e) {
                    log.warn("Failed to purge expired trash entry id={}: {}", entry.getId(), e.getMessage());
                }
            }
            if (cleaned > 0) {
                log.info("Purged {} expired trash entries", cleaned);
            }
            return cleaned;
        } finally {
            releaseClusterLock();
        }
    }

    private boolean tryAcquireClusterLock() {
        try {
            return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(LOCK_KEY, "1", LOCK_TTL));
        } catch (Exception e) {
            log.warn("Redis lock unavailable for TrashExpirationJob, skipping round: {}", e.getMessage());
            return false;
        }
    }

    private void releaseClusterLock() {
        try {
            redisTemplate.delete(LOCK_KEY);
        } catch (Exception ignored) {
        }
    }
}
