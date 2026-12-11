package com.disk.core.service;

import com.disk.common.concurrency.RedisQuotaGuard;
import com.disk.core.cache.FileMetadataCache;
import com.disk.core.entity.FileEntity;
import com.disk.core.entity.PhysicalFileEntity;
import com.disk.core.entity.TrashEntryEntity;
import com.disk.core.mapper.FileMapper;
import com.disk.core.mapper.FileVersionMapper;
import com.disk.core.mapper.FolderMapper;
import com.disk.core.mapper.PhysicalFileMapper;
import com.disk.core.mapper.TrashEntryMapper;
import com.disk.core.mapper.UserMapper;
import com.disk.core.outbox.OutboxEventWriter;
import com.disk.core.tx.DeadlockRetryExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TrashServiceTest {

    @Mock private TrashEntryMapper trashEntryMapper;
    @Mock private FileMapper fileMapper;
    @Mock private FolderMapper folderMapper;
    @Mock private FileVersionMapper fileVersionMapper;
    @Mock private PhysicalFileMapper physicalFileMapper;
    @Mock private UserMapper userMapper;
    @Mock private FolderService folderService;
    @Mock private FileMetadataCache metadataCache;
    @Mock private RedisQuotaGuard quotaGuard;
    @Mock private OutboxEventWriter outboxEventWriter;
    @Mock private TransactionTemplate transactionTemplate;

    private TrashService trashService;

    @BeforeEach
    void setUp() {
        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        trashService = new TrashService(
                trashEntryMapper, fileMapper, folderMapper, fileVersionMapper, physicalFileMapper,
                userMapper, folderService, metadataCache, quotaGuard, outboxEventWriter,
                new DeadlockRetryExecutor(transactionTemplate)
        );
    }

    @Test
    void shouldEnqueueOutboxDeleteWhenLastPhysicalReferenceIsRemoved() {
        long userId = 1L;
        long trashId = 10L;

        TrashEntryEntity entry = new TrashEntryEntity();
        entry.setId(trashId);
        entry.setUserId(userId);
        entry.setResourceType(TrashService.RESOURCE_FILE);
        entry.setResourceId(100L);

        FileEntity file = new FileEntity();
        file.setId(100L);
        file.setUserId(userId);
        file.setPhysicalFileId(500L);

        PhysicalFileEntity physical = new PhysicalFileEntity();
        physical.setId(500L);
        physical.setSize(4096L);
        physical.setStorageKey("blobs/aa/object-500");

        when(trashEntryMapper.selectOne(any())).thenReturn(entry);
        when(fileMapper.selectList(any())).thenReturn(List.of(file));
        when(physicalFileMapper.selectById(500L)).thenReturn(physical);
        when(physicalFileMapper.selectByIdForUpdate(500L)).thenReturn(physical);
        when(fileVersionMapper.selectList(any())).thenReturn(List.of());
        when(fileMapper.findAnyIdByPhysicalFileIdForUpdate(500L)).thenReturn(null);
        when(fileVersionMapper.findAnyIdByPhysicalFileIdForUpdate(500L)).thenReturn(null);

        int enqueued = trashService.permanentlyDelete(userId, trashId);

        assertThat(enqueued).isEqualTo(1);
        verify(userMapper).decrementQuotaSafely(userId, 4096L);
        verify(quotaGuard).evict(userId);
        verify(physicalFileMapper).deleteById(500L);
        verify(outboxEventWriter).enqueueStorageDelete(eq("blobs/aa/object-500"), anyString());
    }

    @Test
    void shouldKeepPhysicalObjectWhenAnotherReferenceStillExists() {
        long userId = 1L;
        long trashId = 11L;

        TrashEntryEntity entry = new TrashEntryEntity();
        entry.setId(trashId);
        entry.setUserId(userId);
        entry.setResourceType(TrashService.RESOURCE_FILE);
        entry.setResourceId(101L);

        FileEntity file = new FileEntity();
        file.setId(101L);
        file.setUserId(userId);
        file.setPhysicalFileId(501L);

        PhysicalFileEntity physical = new PhysicalFileEntity();
        physical.setId(501L);
        physical.setSize(2048L);
        physical.setStorageKey("blobs/bb/shared-501");

        when(trashEntryMapper.selectOne(any())).thenReturn(entry);
        when(fileMapper.selectList(any())).thenReturn(List.of(file));
        when(physicalFileMapper.selectById(501L)).thenReturn(physical);
        when(physicalFileMapper.selectByIdForUpdate(501L)).thenReturn(physical);
        when(fileVersionMapper.selectList(any())).thenReturn(List.of());
        // 仍有其他用户的文件引用该物理对象（当前读锁定探测返回非空文件 ID）
        when(fileMapper.findAnyIdByPhysicalFileIdForUpdate(501L)).thenReturn(999L);
        when(fileVersionMapper.findAnyIdByPhysicalFileIdForUpdate(501L)).thenReturn(null);

        int enqueued = trashService.permanentlyDelete(userId, trashId);

        assertThat(enqueued).isZero();
        verify(userMapper).decrementQuotaSafely(userId, 2048L);
        verify(physicalFileMapper, never()).deleteById(501L);
        verify(outboxEventWriter, never()).enqueueStorageDelete(anyString(), anyString());
    }
}
