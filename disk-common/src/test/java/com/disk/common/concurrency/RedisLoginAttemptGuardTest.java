package com.disk.common.concurrency;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisLoginAttemptGuardTest {

    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;

    @Test
    void shouldBlockLoginWhenFailuresReachThreshold() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("disk:auth:login:fail:alice")).thenReturn("5");

        RedisLoginAttemptGuard guard = new RedisLoginAttemptGuard(redisTemplate, 5, Duration.ofMinutes(15));

        assertThatThrownBy(() -> guard.assertNotLocked("Alice"))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
    }

    @Test
    void shouldAllowBelowThresholdAndSetWindowOnFirstFailure() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("disk:auth:login:fail:bob")).thenReturn("2");
        when(valueOperations.increment("disk:auth:login:fail:bob")).thenReturn(1L);

        RedisLoginAttemptGuard guard = new RedisLoginAttemptGuard(redisTemplate, 5, Duration.ofMinutes(15));

        assertThatCode(() -> guard.assertNotLocked("bob")).doesNotThrowAnyException();
        guard.recordFailure("bob");
        verify(redisTemplate).expire("disk:auth:login:fail:bob", Duration.ofMinutes(15));

        guard.clearFailures("bob");
        verify(redisTemplate).delete("disk:auth:login:fail:bob");
    }
}
