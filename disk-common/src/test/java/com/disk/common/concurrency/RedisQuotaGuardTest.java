package com.disk.common.concurrency;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisQuotaGuardTest {

    @Mock private StringRedisTemplate redisTemplate;
    @Mock private ValueOperations<String, String> valueOps;

    private RedisQuotaGuard quotaGuard;

    @BeforeEach
    void setUp() {
        quotaGuard = new RedisQuotaGuard(redisTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldLoadFromDbWhenCacheUninitializedAndReserve() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenReturn(-1L, 1L);

        boolean reserved = quotaGuard.reserve(9L, 100L, 1000L, () -> 300L);

        assertThat(reserved).isTrue();
        verify(valueOps).setIfAbsent(eq("disk:quota:used:9"), eq("300"), any(Duration.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldThrowQuotaExceededWhenLuaReturnsZero() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenReturn(0L);

        assertThatThrownBy(() -> quotaGuard.reserve(9L, 800L, 1000L, () -> 300L))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.QUOTA_EXCEEDED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldDegradeGracefullyWhenRedisUnavailable() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("Connection refused"));

        boolean reserved = quotaGuard.reserve(9L, 100L, 1000L, () -> 0L);

        assertThat(reserved).isFalse();
    }
}
