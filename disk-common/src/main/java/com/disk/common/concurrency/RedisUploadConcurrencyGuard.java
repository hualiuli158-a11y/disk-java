package com.disk.common.concurrency;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;

/**
 * 基于 Redis + Lua 的分布式并发上传准入限流器。
 * 相比单机 AtomicInteger/Semaphore，多实例集群部署时所有节点共享同一份单用户与全局并发配额。
 */
@Slf4j
public class RedisUploadConcurrencyGuard {

    private static final String USER_KEY_PREFIX = "disk:upload:inflight:user:";
    private static final String GLOBAL_KEY = "disk:upload:inflight:global";

    private final StringRedisTemplate redisTemplate;
    private final int userLimit;
    private final int globalLimit;
    private final long leaseSeconds;
    private final DefaultRedisScript<Long> acquireScript;
    private final DefaultRedisScript<Long> releaseScript;

    public RedisUploadConcurrencyGuard(StringRedisTemplate redisTemplate,
                                       int userLimit,
                                       int globalLimit,
                                       long leaseSeconds) {
        this.redisTemplate = redisTemplate;
        this.userLimit = userLimit;
        this.globalLimit = globalLimit;
        this.leaseSeconds = leaseSeconds;

        this.acquireScript = new DefaultRedisScript<>();
        this.acquireScript.setLocation(new ClassPathResource("lua/upload_concurrency_acquire.lua"));
        this.acquireScript.setResultType(Long.class);

        this.releaseScript = new DefaultRedisScript<>();
        this.releaseScript.setLocation(new ClassPathResource("lua/upload_concurrency_release.lua"));
        this.releaseScript.setResultType(Long.class);
    }

    /**
     * 申请上传并发名额；超限时直接抛出 429 TOO_MANY_REQUESTS。
     * 返回 true 表示本次确实在 Redis 占用了一个名额，需要在 finally 中调用 release。
     */
    public boolean acquire(long userId) {
        String userKey = USER_KEY_PREFIX + userId;
        Long result;
        try {
            result = redisTemplate.execute(
                    acquireScript,
                    List.of(userKey, GLOBAL_KEY),
                    String.valueOf(userLimit),
                    String.valueOf(globalLimit),
                    String.valueOf(leaseSeconds)
            );
        } catch (Exception e) {
            // Redis 不可用时记录告警并降级放行，避免缓存中间件故障阻断核心上传（生产可按策略改为 fail-closed）
            log.warn("Redis upload concurrency guard unavailable, degrading to pass-through: {}", e.getMessage());
            return false;
        }

        if (result == null || result == 1L) {
            return true;
        }
        if (result == 0L) {
            throw new BizException(ErrorCode.TOO_MANY_REQUESTS, "当前用户同时上传任务数已达上限(" + userLimit + ")");
        }
        throw new BizException(ErrorCode.TOO_MANY_REQUESTS, "系统全局并发上传任务繁忙，请稍后重试");
    }

    public void release(long userId, boolean acquired) {
        if (!acquired) {
            return;
        }
        String userKey = USER_KEY_PREFIX + userId;
        try {
            redisTemplate.execute(releaseScript, List.of(userKey, GLOBAL_KEY));
        } catch (Exception e) {
            log.warn("Failed to release upload concurrency slot for user {}: {}", userId, e.getMessage());
        }
    }
}
