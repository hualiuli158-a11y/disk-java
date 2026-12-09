package com.disk.core.cache;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * 热点文件元数据二级缓存：Caffeine（L1 本地内存） + Redis（L2 分布式缓存）。
 * - 读路径：L1 -> L2 -> MySQL（回填 L2 & L1）。
 * - 防缓存穿透：DB 未命中时写入短 TTL 空值占位符，拦截恶意/无效 fileId 重复回源。
 * - 防缓存雪崩：L2 TTL 叠加随机抖动，避免大批量热点 key 同时过期。
 * - 写路径一致性：支持事务提交后再失效（afterCommit），并通过 Redis Pub/Sub 广播清理集群其他节点 L1 缓存。
 */
@Slf4j
@Component
public class FileMetadataCache {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FileDownloadMeta(
            long fileId,
            long userId,
            String name,
            String storageKey,
            String sha256,
            long size,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            LocalDateTime updatedAt
    ) {
        public FileDownloadMeta(long fileId, long userId, String name, String storageKey, String sha256, long size) {
            this(fileId, userId, name, storageKey, sha256, size, null);
        }
    }

    public static final String EVICT_CHANNEL = "disk:cache:file:meta:evict";

    private static final String REDIS_KEY_PREFIX = "disk:file:meta:";
    private static final String NULL_MARKER = "__NULL__";
    private static final Duration BASE_REDIS_TTL = Duration.ofMinutes(15);
    private static final int TTL_JITTER_SECONDS = 180;
    private static final Duration NULL_TTL = Duration.ofSeconds(30);

    private final Cache<Long, FileDownloadMeta> localCache;
    private final Cache<Long, Boolean> nullLocalCache;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public FileMetadataCache(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.localCache = Caffeine.newBuilder()
                .maximumSize(10_000)
                .expireAfterWrite(Duration.ofMinutes(2))
                .build();
        this.nullLocalCache = Caffeine.newBuilder()
                .maximumSize(20_000)
                .expireAfterWrite(NULL_TTL)
                .build();
    }

    public Optional<FileDownloadMeta> getOrLoad(long fileId, Supplier<Optional<FileDownloadMeta>> dbLoader) {
        // 1. 先查 L1 Caffeine 本地缓存（纳秒级）
        FileDownloadMeta local = localCache.getIfPresent(fileId);
        if (local != null) {
            return Optional.of(local);
        }
        if (Boolean.TRUE.equals(nullLocalCache.getIfPresent(fileId))) {
            return Optional.empty();
        }

        // 2. 再查 L2 Redis 分布式缓存（毫秒级）
        String redisKey = REDIS_KEY_PREFIX + fileId;
        try {
            String raw = redisTemplate.opsForValue().get(redisKey);
            if (NULL_MARKER.equals(raw)) {
                nullLocalCache.put(fileId, Boolean.TRUE);
                return Optional.empty();
            }
            if (raw != null && !raw.isBlank()) {
                FileDownloadMeta cached = objectMapper.readValue(raw, FileDownloadMeta.class);
                localCache.put(fileId, cached);
                return Optional.of(cached);
            }
        } catch (Exception e) {
            log.warn("Redis metadata cache read failed for fileId={}, falling back to DB: {}", fileId, e.getMessage());
        }

        // 3. 回源 MySQL 并回填 L2 & L1（未命中则写入短 TTL 空值防穿透）
        Optional<FileDownloadMeta> loaded = dbLoader.get();
        if (loaded.isPresent()) {
            FileDownloadMeta meta = loaded.get();
            nullLocalCache.invalidate(fileId);
            localCache.put(fileId, meta);
            try {
                redisTemplate.opsForValue().set(redisKey, objectMapper.writeValueAsString(meta), jitteredTtl());
            } catch (Exception e) {
                log.warn("Redis metadata cache write failed for fileId={}: {}", fileId, e.getMessage());
            }
        } else {
            nullLocalCache.put(fileId, Boolean.TRUE);
            try {
                redisTemplate.opsForValue().set(redisKey, NULL_MARKER, NULL_TTL);
            } catch (Exception e) {
                log.warn("Redis metadata null-marker write failed for fileId={}: {}", fileId, e.getMessage());
            }
        }
        return loaded;
    }

    /**
     * 事务提交后再失效缓存，避免事务未 commit 前删缓存导致并发读回填旧数据，或事务回滚时误删缓存。
     * 若当前无活跃事务，则立即执行失效。
     */
    public void evictAfterCommit(long fileId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict(fileId);
                }
            });
        } else {
            evict(fileId);
        }
    }

    public void evict(long fileId) {
        invalidateLocal(fileId);
        try {
            redisTemplate.delete(REDIS_KEY_PREFIX + fileId);
            redisTemplate.convertAndSend(EVICT_CHANNEL, String.valueOf(fileId));
        } catch (Exception e) {
            log.warn("Redis metadata cache evict/broadcast failed for fileId={}: {}", fileId, e.getMessage());
        }
    }

    /**
     * 仅失效当前节点 L1 缓存（供 Redis Pub/Sub 集群广播监听回调调用）。
     */
    public void invalidateLocal(long fileId) {
        localCache.invalidate(fileId);
        nullLocalCache.invalidate(fileId);
    }

    private Duration jitteredTtl() {
        long jitterSeconds = ThreadLocalRandom.current().nextInt(TTL_JITTER_SECONDS + 1);
        return BASE_REDIS_TTL.plusSeconds(jitterSeconds);
    }
}
