package com.disk.core.job;

import com.disk.core.entity.PhysicalFileEntity;
import com.disk.core.mapper.PhysicalFileMapper;
import com.disk.core.outbox.OutboxEventWriter;
import com.disk.storage.ObjectStorageClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrphanObjectSweepJobTest {

    @Mock private ObjectStorageClient storageClient;
    @Mock private PhysicalFileMapper physicalFileMapper;
    @Mock private OutboxEventWriter outboxEventWriter;
    @Mock private StringRedisTemplate redisTemplate;

    @InjectMocks
    private OrphanObjectSweepJob sweepJob;

    @Test
    void shouldEnqueueOnlyExpiredUnreferencedOrphanObjects() throws Exception {
        long cutoff = 1_000_000L;

        // 1. 仍在保护窗口内的新对象（modified > cutoff）-> 必须跳过
        var fresh = new ObjectStorageClient.StoredObjectMeta("blobs/01/fresh", 100, cutoff + 5_000);
        // 2. 老对象但仍被 physical_files 引用 -> 必须保留
        var referenced = new ObjectStorageClient.StoredObjectMeta("blobs/02/referenced", 200, cutoff - 10_000);
        // 3. 老对象且无任何引用 -> 真正的孤儿对象，应写入 Outbox 清理
        var orphan = new ObjectStorageClient.StoredObjectMeta("blobs/03/orphan", 300, cutoff - 20_000);

        when(storageClient.list("blobs/", "", 500)).thenReturn(List.of(fresh, referenced, orphan));

        PhysicalFileEntity dbRef = new PhysicalFileEntity();
        dbRef.setStorageKey("blobs/02/referenced");
        when(physicalFileMapper.selectList(any())).thenReturn(List.of(dbRef));

        int enqueued = sweepJob.sweepWithCutoff(cutoff);

        assertThat(enqueued).isEqualTo(1);
        verify(outboxEventWriter).enqueueStorageDelete("blobs/03/orphan", "orphan_sweep");
        verifyNoMoreInteractions(outboxEventWriter);
    }
}
