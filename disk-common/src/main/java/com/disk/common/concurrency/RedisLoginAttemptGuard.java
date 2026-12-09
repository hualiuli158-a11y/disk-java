package com.disk.common.concurrency;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * 基于 Redis 的账号级登录防爆破守卫。
 * 弥补网关层 IP 限流无法拦截分布式换 IP 撞库的短板：
 * 同一账号在观察窗口内连续登录失败达到阈值后临时锁定，登录成功自动清零。
 */
@Slf4j
public class RedisLoginAttemptGuard {

    private static final String FAIL_KEY_PREFIX = "disk:auth:login:fail:";

    private final StringRedisTemplate redisTemplate;
    private final int maxAttempts;
    private final Duration lockWindow;

    public RedisLoginAttemptGuard(StringRedisTemplate redisTemplate, int maxAttempts, Duration lockWindow) {
        this.redisTemplate = redisTemplate;
        this.maxAttempts = maxAttempts;
        this.lockWindow = lockWindow;
    }

    /**
     * 登录前校验该账号是否已处于锁定状态。
     */
    public void assertNotLocked(String username) {
        if (username == null || username.isBlank()) {
            return;
        }
        String key = FAIL_KEY_PREFIX + username.trim().toLowerCase();
        try {
            String raw = redisTemplate.opsForValue().get(key);
            if (raw != null && Long.parseLong(raw) >= maxAttempts) {
                throw new BizException(ErrorCode.TOO_MANY_REQUESTS,
                        "登录失败次数过多，账号已临时锁定，请 " + lockWindow.toMinutes() + " 分钟后重试");
            }
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Redis login attempt check unavailable for user={}: {}", username, e.getMessage());
        }
    }

    /**
     * 记录一次密码错误；首次失败时写入过期时间窗口。
     */
    public void recordFailure(String username) {
        if (username == null || username.isBlank()) {
            return;
        }
        String key = FAIL_KEY_PREFIX + username.trim().toLowerCase();
        try {
            Long count = redisTemplate.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redisTemplate.expire(key, lockWindow);
            }
        } catch (Exception e) {
            log.warn("Redis login failure record unavailable for user={}: {}", username, e.getMessage());
        }
    }

    /**
     * 登录成功后清除失败计数。
     */
    public void clearFailures(String username) {
        if (username == null || username.isBlank()) {
            return;
        }
        String key = FAIL_KEY_PREFIX + username.trim().toLowerCase();
        try {
            redisTemplate.delete(key);
        } catch (Exception e) {
            log.warn("Redis login failure clear unavailable for user={}: {}", username, e.getMessage());
        }
    }
}
