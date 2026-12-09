package com.disk.common.concurrency;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

/**
 * 基于 Redis + Lua 的分布式配额原子预扣守卫。
 * 上传开始前在内存层快速拦截超配额请求，避免白白把几十 MB 文件流写进对象存储后再在 MySQL 事务里失败回滚。
 * 最终一致性仍由 MySQL 原子条件 UPDATE（used_quota + delta <= quota_limit）兜底。
 */
@Slf4j
public class RedisQuotaGuard {

    private static final String QUOTA_KEY_PREFIX = "disk:quota:used:";
    private static final Duration CACHE_TTL = Duration.ofMinutes(10);
    private static final int TTL_JITTER_SECONDS = 120;

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> reserveScript;
    private final DefaultRedisScript<Long> rollbackScript;

    public RedisQuotaGuard(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;

        this.reserveScript = new DefaultRedisScript<>();
        this.reserveScript.setLocation(new ClassPathResource("lua/quota_reserve.lua"));
        this.reserveScript.setResultType(Long.class);

        this.rollbackScript = new DefaultRedisScript<>();
        this.rollbackScript.setLocation(new ClassPathResource("lua/quota_rollback.lua"));
        this.rollbackScript.setResultType(Long.class);
    }

    /**
     * 原子预扣配额。返回 true 表示 Redis 预扣成功，上传失败时需调用 rollback。
     */
    public boolean reserve(long userId, long deltaBytes, long quotaLimit, LongSupplier dbUsedQuotaLoader) {
        if (deltaBytes <= 0) {
            return false;
        }
        String key = QUOTA_KEY_PREFIX + userId;
        try {
            Long res = redisTemplate.execute(
                    reserveScript,
                    List.of(key),
                    String.valueOf(deltaBytes),
                    String.valueOf(quotaLimit)
            );
            if (res != null && res == -1L) {
                // 缓存未初始化：回源 MySQL 加载当前已用配额（SET NX 防止覆盖并发更新，TTL 叠加随机抖动防雪崩）
                long currentUsed = dbUsedQuotaLoader.getAsLong();
                Duration ttl = CACHE_TTL.plusSeconds(ThreadLocalRandom.current().nextInt(TTL_JITTER_SECONDS + 1));
                redisTemplate.opsForValue().setIfAbsent(key, String.valueOf(currentUsed), ttl);
                res = redisTemplate.execute(
                        reserveScript,
                        List.of(key),
                        String.valueOf(deltaBytes),
                        String.valueOf(quotaLimit)
                );
            }
            if (res != null && res == 0L) {
                throw new BizException(ErrorCode.QUOTA_EXCEEDED, "剩余存储空间不足");
            }
            return res != null && res == 1L;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Redis quota guard unavailable, falling back to MySQL atomic update: {}", e.getMessage());
            return false;
        }
    }

    public void rollback(long userId, long deltaBytes, boolean reserved) {
        if (!reserved || deltaBytes <= 0) {
            return;
        }
        String key = QUOTA_KEY_PREFIX + userId;
        try {
            redisTemplate.execute(rollbackScript, List.of(key), String.valueOf(deltaBytes));
        } catch (Exception e) {
            log.warn("Failed to rollback Redis quota for user {}: {}", userId, e.getMessage());
        }
    }

    public void evict(long userId) {
        try {
            redisTemplate.delete(QUOTA_KEY_PREFIX + userId);
        } catch (Exception e) {
            log.warn("Failed to evict Redis quota cache for user {}: {}", userId, e.getMessage());
        }
    }
}
