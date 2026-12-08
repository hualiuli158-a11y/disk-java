package com.disk.core.job;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.disk.core.entity.PhysicalFileEntity;
import com.disk.core.mapper.PhysicalFileMapper;
import com.disk.core.outbox.OutboxEventWriter;
import com.disk.storage.ObjectStorageClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 孤儿物理对象定时巡检任务：
 * 1. 使用 C++ gRPC 存储节点的游标分页接口 List(prefix="blobs/", afterKey, limit=500) 逐页遍历对象
 * 2. 跳过保护窗口（默认 10 分钟内）刚写入的对象，防止误删正在上传提交中的文件
 * 3. 与 MySQL physical_files.storage_key 批量比对，将无引用的孤儿对象写入 Outbox 异步删除
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrphanObjectSweepJob {

    private static final String LOCK_KEY = "disk:job:lock:orphan_sweep";
    private static final Duration LOCK_TTL = Duration.ofMinutes(30);
    private static final String BLOB_PREFIX = "blobs/";
    private static final int PAGE_SIZE = 500;

    private final ObjectStorageClient storageClient;
    private final PhysicalFileMapper physicalFileMapper;
    private final OutboxEventWriter outboxEventWriter;
    private final StringRedisTemplate redisTemplate;

    @Value("${disk.jobs.orphan-grace-minutes:10}")
    private long graceMinutes = 10;

    @Scheduled(cron = "${disk.jobs.orphan-sweep-cron:0 30 3 * * ?}")
    public int sweepOrphanObjects() {
        if (!tryAcquireClusterLock()) {
            return 0;
        }
        try {
            return sweepWithCutoff(System.currentTimeMillis() - Duration.ofMinutes(graceMinutes).toMillis());
        } finally {
            releaseClusterLock();
        }
    }

    /**
     * 核心游标分页扫描逻辑（独立抽出便于单元测试验证）。
     */
    int sweepWithCutoff(long cutoffUnixMs) {
        String afterKey = "";
        int enqueuedOrphans = 0;

        while (true) {
            List<ObjectStorageClient.StoredObjectMeta> page;
            try {
                page = storageClient.list(BLOB_PREFIX, afterKey, PAGE_SIZE);
            } catch (Exception e) {
                log.error("Failed to list storage objects afterKey={}: {}", afterKey, e.getMessage());
                break;
            }
            if (page == null || page.isEmpty()) {
                break;
            }

            // 推进游标到本页最后一个 key
            afterKey = page.get(page.size() - 1).key();

            // 仅检查早于保护窗口的对象，避免误删仍在上传中的临时文件
            List<String> candidateKeys = page.stream()
                    .filter(meta -> meta.modifiedAtUnixMs() <= cutoffUnixMs)
                    .map(ObjectStorageClient.StoredObjectMeta::key)
                    .toList();

            if (!candidateKeys.isEmpty()) {
                List<PhysicalFileEntity> referenced = physicalFileMapper.selectList(
                        new LambdaQueryWrapper<PhysicalFileEntity>()
                                .in(PhysicalFileEntity::getStorageKey, candidateKeys)
                );
                Set<String> referencedKeys = referenced.stream()
                        .map(PhysicalFileEntity::getStorageKey)
                        .collect(Collectors.toSet());

                for (String key : candidateKeys) {
                    if (!referencedKeys.contains(key)) {
                        outboxEventWriter.enqueueStorageDelete(key, "orphan_sweep");
                        enqueuedOrphans++;
                    }
                }
            }

            if (page.size() < PAGE_SIZE) {
                break;
            }
        }

        if (enqueuedOrphans > 0) {
            log.info("Enqueued {} orphan storage objects for asynchronous cleanup", enqueuedOrphans);
        }
        return enqueuedOrphans;
    }

    private boolean tryAcquireClusterLock() {
        try {
            return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(LOCK_KEY, "1", LOCK_TTL));
        } catch (Exception e) {
            log.warn("Redis lock unavailable for OrphanObjectSweepJob, skipping round: {}", e.getMessage());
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
