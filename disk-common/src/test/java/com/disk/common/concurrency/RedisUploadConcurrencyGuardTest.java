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
import org.springframework.data.redis.core.script.RedisScript;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisUploadConcurrencyGuardTest {

    @Mock private StringRedisTemplate redisTemplate;

    private RedisUploadConcurrencyGuard guard;

    @BeforeEach
    void setUp() {
        guard = new RedisUploadConcurrencyGuard(redisTemplate, 2, 16, 300L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldRejectWhenUserOrGlobalLimitReached() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any(), any()))
                .thenReturn(0L, -1L);

        assertThatThrownBy(() -> guard.acquire(1L))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.TOO_MANY_REQUESTS);

        assertThatThrownBy(() -> guard.acquire(1L))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldFailOpenWhenRedisDownAndSkipRelease() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("Redis down"));

        String permit = guard.acquire(1L);
        assertThat(permit).isNull();

        guard.release(1L, permit);
        verify(redisTemplate, never()).execute(any(RedisScript.class), anyList(), any());
    }
}
