package com.disk.common.concurrency;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 基于 Redis SET NX EX + Lua 原子校验释放的轻量分布式锁。
 * 相比直接 setIfAbsent(key, "1") + delete(key)：
 * - 每次加锁生成唯一 token，解锁时通过 Lua 脚本校验 token 一致才删除
 * - 彻底避免业务执行超时导致锁自动过期后，误删其他实例新抢到的锁
 */
@Slf4j
public class RedisDistributedLock {

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> releaseScript;

    public RedisDistributedLock(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.releaseScript = new DefaultRedisScript<>();
        this.releaseScript.setLocation(new ClassPathResource("lua/lock_release.lua"));
        this.releaseScript.setResultType(Long.class);
    }

    /**
     * 尝试加锁。成功返回本次持锁的唯一 token；未抢到锁或 Redis 异常返回 Optional.empty()。
     */
    public Optional<String> tryLock(String key, Duration ttl) {
        String token = UUID.randomUUID().toString();
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, token, ttl);
            return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
        } catch (Exception e) {
            log.warn("Redis distributed lock unavailable for key={}: {}", key, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 仅当 Redis 中当前值仍等于传入 token 时原子释放锁。
     */
    public boolean unlock(String key, String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        try {
            Long res = redisTemplate.execute(releaseScript, List.of(key), token);
            return res != null && res == 1L;
        } catch (Exception e) {
            log.warn("Failed to release Redis distributed lock for key={}: {}", key, e.getMessage());
            return false;
        }
    }
}
