package com.disk.core.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FileMetadataCacheTest {

    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;

    @Test
    void shouldHitLocalCacheAfterFirstLoadAndReloadAfterEvict() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(anyString())).thenReturn(null);

        FileMetadataCache cache = new FileMetadataCache(redisTemplate, new ObjectMapper());
        AtomicInteger dbHits = new AtomicInteger(0);
        FileMetadataCache.FileDownloadMeta meta = new FileMetadataCache.FileDownloadMeta(
                100L, 1L, "demo.txt", "blobs/ab/demo", "a".repeat(64), 128L
        );

        Optional<FileMetadataCache.FileDownloadMeta> first = cache.getOrLoad(100L, () -> {
            dbHits.incrementAndGet();
            return Optional.of(meta);
        });
        Optional<FileMetadataCache.FileDownloadMeta> second = cache.getOrLoad(100L, () -> {
            dbHits.incrementAndGet();
            return Optional.of(meta);
        });

        assertThat(first).contains(meta);
        assertThat(second).contains(meta);
        assertThat(dbHits.get()).isEqualTo(1);

        cache.evict(100L);
        cache.getOrLoad(100L, () -> {
            dbHits.incrementAndGet();
            return Optional.of(meta);
        });
        assertThat(dbHits.get()).isEqualTo(2);
    }
}
