package com.disk.core.cache;

import com.disk.core.entity.FolderEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * 用户根目录二级缓存（Caffeine L1 + Redis L2）。
 * 每个用户的根目录在注册时创建，且业务上禁止重命名、移动或删除，属于天然只读热数据，
 * 缓存后可彻底省去目录浏览与回收站恢复时的根目录查库开销。
 */
@Slf4j
@Component
public class RootFolderCache {

    private static final String REDIS_KEY_PREFIX = "disk:folder:root:";
    private static final Duration BASE_REDIS_TTL = Duration.ofHours(6);
    private static final int TTL_JITTER_SECONDS = 600;

    private final Cache<Long, FolderEntity> localCache;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RootFolderCache(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.localCache = Caffeine.newBuilder()
                .maximumSize(10_000)
                .expireAfterWrite(Duration.ofMinutes(30))
                .build();
    }

    public Optional<FolderEntity> getOrLoad(long userId, Supplier<Optional<FolderEntity>> dbLoader) {
        FolderEntity local = localCache.getIfPresent(userId);
        if (local != null) {
            return Optional.of(local);
        }

        String redisKey = REDIS_KEY_PREFIX + userId;
        try {
            String raw = redisTemplate.opsForValue().get(redisKey);
            if (raw != null && !raw.isBlank()) {
                FolderEntity cached = objectMapper.readValue(raw, FolderEntity.class);
                localCache.put(userId, cached);
                return Optional.of(cached);
            }
        } catch (Exception e) {
            log.warn("Redis root folder cache read failed for userId={}: {}", userId, e.getMessage());
        }

        Optional<FolderEntity> loaded = dbLoader.get();
        loaded.ifPresent(root -> {
            localCache.put(userId, root);
            try {
                Duration ttl = BASE_REDIS_TTL.plusSeconds(ThreadLocalRandom.current().nextInt(TTL_JITTER_SECONDS + 1));
                redisTemplate.opsForValue().set(redisKey, objectMapper.writeValueAsString(root), ttl);
            } catch (Exception e) {
                log.warn("Redis root folder cache write failed for userId={}: {}", userId, e.getMessage());
            }
        });
        return loaded;
    }
}
