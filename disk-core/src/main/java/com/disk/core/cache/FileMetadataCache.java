package com.disk.core.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 热点文件元数据二级缓存：Caffeine（L1 本地内存） + Redis（L2 分布式缓存）。
 * 读路径：L1 -> L2 -> MySQL（回填 L2 & L1）。
 * 写路径（重命名/移动/删除）：主动失效 L1 与 L2。
 */
@Slf4j
@Component
public class FileMetadataCache {

    public record FileDownloadMeta(
            long fileId,
            long userId,
            String name,
            String storageKey,
            String sha256,
            long size
    ) {}

    private static final String REDIS_KEY_PREFIX = "disk:file:meta:";
    private static final Duration REDIS_TTL = Duration.ofMinutes(15);

    private final Cache<Long, FileDownloadMeta> localCache;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public FileMetadataCache(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.localCache = Caffeine.newBuilder()
                .maximumSize(10_000)
                .expireAfterWrite(Duration.ofMinutes(2))
                .build();
    }

    public Optional<FileDownloadMeta> getOrLoad(long fileId, Supplier<Optional<FileDownloadMeta>> dbLoader) {
        // 1. 先查 L1 Caffeine 本地缓存（纳秒级）
        FileDownloadMeta local = localCache.getIfPresent(fileId);
        if (local != null) {
            return Optional.of(local);
        }

        // 2. 再查 L2 Redis 分布式缓存（毫秒级）
        String redisKey = REDIS_KEY_PREFIX + fileId;
        try {
            String json = redisTemplate.opsForValue().get(redisKey);
            if (json != null && !json.isBlank()) {
                FileDownloadMeta cached = objectMapper.readValue(json, FileDownloadMeta.class);
                localCache.put(fileId, cached);
                return Optional.of(cached);
            }
        } catch (Exception e) {
            log.warn("Redis metadata cache read failed for fileId={}, falling back to DB: {}", fileId, e.getMessage());
        }

        // 3. 回源 MySQL 并回填 L2 & L1
        Optional<FileDownloadMeta> loaded = dbLoader.get();
        loaded.ifPresent(meta -> {
            localCache.put(fileId, meta);
            try {
                redisTemplate.opsForValue().set(redisKey, objectMapper.writeValueAsString(meta), REDIS_TTL);
            } catch (Exception e) {
                log.warn("Redis metadata cache write failed for fileId={}: {}", fileId, e.getMessage());
            }
        });
        return loaded;
    }

    public void evict(long fileId) {
        localCache.invalidate(fileId);
        try {
            redisTemplate.delete(REDIS_KEY_PREFIX + fileId);
        } catch (Exception e) {
            log.warn("Redis metadata cache evict failed for fileId={}: {}", fileId, e.getMessage());
        }
    }
}
