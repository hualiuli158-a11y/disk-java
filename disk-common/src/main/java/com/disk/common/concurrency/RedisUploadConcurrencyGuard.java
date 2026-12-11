package com.disk.common.concurrency;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.UUID;

/**
 * 基于 Redis ZSET 独立租约 + Lua 的分布式并发上传准入限流器。
 * 每次上传生成唯一 permitToken 并写入到期时间戳 score：
 * - 任一节点宕机泄漏的名额在租约到期后会被 ZREMRANGEBYSCORE 独立精准回收，不受持续流量刷新全局 key TTL 的影响；
 * - 释放时按 permitToken 幂等 ZREM，不会误扣其他并发请求的名额。
 */
@Slf4j
public class RedisUploadConcurrencyGuard {

    private static final String USER_KEY_PREFIX = "disk:upload:lease:user:";
    private static final String GLOBAL_KEY = "disk:upload:lease:global";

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
     * 申请上传并发租约；超限时直接抛出 429 TOO_MANY_REQUESTS。
     * 返回非空 permitToken 表示已在 Redis 占用租约，需在 finally 中传入 release；
     * 若 Redis 故障降级放行则返回 null。
     */
    public String acquire(long userId) {
        String userKey = USER_KEY_PREFIX + userId;
        String permitToken = UUID.randomUUID().toString();
        long nowMs = System.currentTimeMillis();
        long expireAtMs = nowMs + leaseSeconds * 1000L;
        long containerTtlSeconds = leaseSeconds + 60L;

        Long result;
        try {
            result = redisTemplate.execute(
                    acquireScript,
                    List.of(userKey, GLOBAL_KEY),
                    String.valueOf(userLimit),
                    String.valueOf(globalLimit),
                    String.valueOf(nowMs),
                    String.valueOf(expireAtMs),
                    permitToken,
                    String.valueOf(containerTtlSeconds)
            );
        } catch (Exception e) {
            log.warn("Redis upload concurrency guard unavailable, degrading to pass-through: {}", e.getMessage());
            return null;
        }

        if (result == null || result == 1L) {
            return permitToken;
        }
        if (result == 0L) {
            throw new BizException(ErrorCode.TOO_MANY_REQUESTS, "当前用户同时上传任务数已达上限(" + userLimit + ")");
        }
        throw new BizException(ErrorCode.TOO_MANY_REQUESTS, "系统全局并发上传任务繁忙，请稍后重试");
    }

    public void release(long userId, String permitToken) {
        if (permitToken == null || permitToken.isBlank()) {
            return;
        }
        String userKey = USER_KEY_PREFIX + userId;
        try {
            redisTemplate.execute(releaseScript, List.of(userKey, GLOBAL_KEY), permitToken);
        } catch (Exception e) {
            log.warn("Failed to release upload concurrency lease for user {}: {}", userId, e.getMessage());
        }
    }
}
