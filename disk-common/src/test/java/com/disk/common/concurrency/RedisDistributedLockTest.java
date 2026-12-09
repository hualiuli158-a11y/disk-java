package com.disk.common.concurrency;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisDistributedLockTest {

    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;

    @Test
    void shouldAcquireUniqueTokenAndReleaseViaLuaScript() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("disk:job:lock:test"), anyString(), eq(Duration.ofMinutes(5))))
                .thenReturn(true);
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of("disk:job:lock:test")), anyString()))
                .thenReturn(1L);

        RedisDistributedLock lock = new RedisDistributedLock(redisTemplate);
        Optional<String> token = lock.tryLock("disk:job:lock:test", Duration.ofMinutes(5));

        assertThat(token).isPresent();
        boolean released = lock.unlock("disk:job:lock:test", token.get());
        assertThat(released).isTrue();
        verify(redisTemplate).execute(any(RedisScript.class), eq(List.of("disk:job:lock:test")), eq(token.get()));
    }

    @Test
    void shouldReturnEmptyWhenLockAlreadyHeld() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("disk:job:lock:test"), anyString(), eq(Duration.ofMinutes(5))))
                .thenReturn(false);

        RedisDistributedLock lock = new RedisDistributedLock(redisTemplate);
        assertThat(lock.tryLock("disk:job:lock:test", Duration.ofMinutes(5))).isEmpty();
    }
}
