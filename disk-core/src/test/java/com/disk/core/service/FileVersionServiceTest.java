package com.disk.core.service;

import com.disk.common.concurrency.RedisQuotaGuard;
import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.cache.FileMetadataCache;
import com.disk.core.entity.FileEntity;
import com.disk.core.entity.FileVersionEntity;
import com.disk.core.entity.PhysicalFileEntity;
import com.disk.core.mapper.FileMapper;
import com.disk.core.mapper.FileVersionMapper;
import com.disk.core.mapper.PhysicalFileMapper;
import com.disk.core.mapper.UserMapper;
import com.disk.core.outbox.OutboxEventWriter;
import com.disk.core.tx.DeadlockRetryExecutor;
import com.disk.storage.ObjectStorageClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FileVersionServiceTest {

    @Mock private FileMapper fileMapper;
    @Mock private FileVersionMapper fileVersionMapper;
    @Mock private PhysicalFileMapper physicalFileMapper;
    @Mock private UserMapper userMapper;
    @Mock private ObjectStorageClient storageClient;
    @Mock private FileMetadataCache metadataCache;
    @Mock private RedisQuotaGuard quotaGuard;
    @Mock private OutboxEventWriter outboxEventWriter;
    @Mock private TransactionTemplate transactionTemplate;

    private FileVersionService service;

    @BeforeEach
    void setUp() {
        service = new FileVersionService(
                fileMapper, fileVersionMapper, physicalFileMapper, userMapper,
                storageClient, metadataCache, quotaGuard, outboxEventWriter,
                new DeadlockRetryExecutor(transactionTemplate)
        );
        lenient().when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
    }

    @Test
    void shouldParseValidStrongEtagAndRejectMissingOrWeak() {
        String validSha = "a".repeat(64);
        assertThat(service.parseStrongSha256Etag("\"" + validSha + "\"")).isEqualTo(validSha);

        assertThatThrownBy(() -> service.parseStrongSha256Etag(null))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.PRECONDITION_REQUIRED);

        assertThatThrownBy(() -> service.parseStrongSha256Etag("W/\"" + validSha + "\""))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.BAD_REQUEST);
    }

    @Test
    void shouldUpdateContentWithForUpdateAndCasCreateVersionAndEvictCaches() throws Exception {
        long userId = 1L;
        long fileId = 10L;
        String oldSha = "1".repeat(64);
        byte[] newBytes = "updated markdown content".getBytes(StandardCharsets.UTF_8);

        FileEntity file = new FileEntity();
        file.setId(fileId);
        file.setUserId(userId);
        file.setName("readme.md");
        file.setPhysicalFileId(100L);
        file.setDeletionKey("");

        PhysicalFileEntity oldPhysical = new PhysicalFileEntity();
        oldPhysical.setId(100L);
        oldPhysical.setSha256(oldSha);
        oldPhysical.setSize(10L);
        oldPhysical.setStorageKey("blobs/11/old");

        when(fileMapper.selectOne(any())).thenReturn(file);
        when(fileMapper.selectActiveForUpdate(userId, fileId)).thenReturn(file);
        when(physicalFileMapper.selectById(100L)).thenReturn(oldPhysical);
        when(physicalFileMapper.selectOne(any())).thenReturn(null);
        when(physicalFileMapper.selectBySha256ForUpdate(anyString())).thenReturn(null);
        when(storageClient.put(anyString(), any())).thenReturn((long) newBytes.length);
        when(userMapper.incrementQuotaIfEnough(userId, newBytes.length - 10L)).thenReturn(1);
        doAnswer(inv -> {
            PhysicalFileEntity p = inv.getArgument(0);
            p.setId(200L);
            return 1;
        }).when(physicalFileMapper).insert(any(PhysicalFileEntity.class));
        when(fileMapper.compareAndSwapPhysicalFile(eq(fileId), eq(userId), eq(100L), eq(200L), any()))
                .thenReturn(1);
        when(physicalFileMapper.selectByIdForUpdate(100L)).thenReturn(oldPhysical);
        when(fileMapper.findAnyIdByPhysicalFileIdForUpdate(100L)).thenReturn(null);
        when(fileVersionMapper.findAnyIdByPhysicalFileIdForUpdate(100L)).thenReturn(1L);

        FileVersionService.UpdateContentResult res =
                service.updateFileContent(userId, fileId, oldSha, newBytes, true);

        assertThat(res.id()).isEqualTo(fileId);
        assertThat(res.size()).isEqualTo(newBytes.length);
        verify(fileMapper).compareAndSwapPhysicalFile(eq(fileId), eq(userId), eq(100L), eq(200L), any());
        verify(fileVersionMapper).insert(any(FileVersionEntity.class));
        verify(metadataCache).evict(fileId);
        verify(quotaGuard).evict(userId);
    }

    @Test
    void shouldRejectWith412WhenCompareAndSwapFailsUnderConcurrency() throws Exception {
        long userId = 1L;
        long fileId = 10L;
        String oldSha = "a".repeat(64);
        byte[] newBytes = "concurrent edit".getBytes(StandardCharsets.UTF_8);

        FileEntity file = new FileEntity();
        file.setId(fileId);
        file.setUserId(userId);
        file.setName("doc.md");
        file.setPhysicalFileId(100L);
        file.setDeletionKey("");

        PhysicalFileEntity oldPhysical = new PhysicalFileEntity();
        oldPhysical.setId(100L);
        oldPhysical.setSha256(oldSha);
        oldPhysical.setSize(10L);

        when(fileMapper.selectOne(any())).thenReturn(file);
        when(fileMapper.selectActiveForUpdate(userId, fileId)).thenReturn(file);
        when(physicalFileMapper.selectById(100L)).thenReturn(oldPhysical);
        when(physicalFileMapper.selectOne(any())).thenReturn(null);
        when(physicalFileMapper.selectBySha256ForUpdate(anyString())).thenReturn(null);
        when(storageClient.put(anyString(), any())).thenReturn((long) newBytes.length);
        when(userMapper.incrementQuotaIfEnough(eq(userId), anyLong())).thenReturn(1);
        doAnswer(inv -> {
            PhysicalFileEntity p = inv.getArgument(0);
            p.setId(205L);
            return 1;
        }).when(physicalFileMapper).insert(any(PhysicalFileEntity.class));
        // 模拟 CAS 更新匹配行数为 0（已被另一并发请求率先更新）
        when(fileMapper.compareAndSwapPhysicalFile(eq(fileId), eq(userId), eq(100L), eq(205L), any()))
                .thenReturn(0);

        assertThatThrownBy(() -> service.updateFileContent(userId, fileId, oldSha, newBytes, false))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.PRECONDITION_FAILED);

        // 验证新写入的未提交物理对象已触发同步补偿删除
        verify(storageClient).delete(anyString());
    }

    @Test
    void shouldRestorePreviousVersionAndAppendRestoreRecord() {
        long userId = 1L;
        long fileId = 10L;
        long versionId = 5L;
        String currentSha = "c".repeat(64);
        String oldSha = "d".repeat(64);

        FileEntity file = new FileEntity();
        file.setId(fileId);
        file.setUserId(userId);
        file.setName("doc.md");
        file.setPhysicalFileId(200L);
        file.setDeletionKey("");

        FileVersionEntity targetVersion = new FileVersionEntity();
        targetVersion.setId(versionId);
        targetVersion.setFileId(fileId);
        targetVersion.setPhysicalFileId(100L);
        targetVersion.setCreatedAt(LocalDateTime.now().minusHours(1));

        PhysicalFileEntity currentPhysical = new PhysicalFileEntity();
        currentPhysical.setId(200L);
        currentPhysical.setSha256(currentSha);
        currentPhysical.setSize(100L);
        currentPhysical.setStorageKey("blobs/cc/cur");

        PhysicalFileEntity oldPhysical = new PhysicalFileEntity();
        oldPhysical.setId(100L);
        oldPhysical.setSha256(oldSha);
        oldPhysical.setSize(40L);
        oldPhysical.setStorageKey("blobs/dd/old");

        when(fileMapper.selectOne(any())).thenReturn(file);
        when(fileMapper.selectActiveForUpdate(userId, fileId)).thenReturn(file);
        when(fileVersionMapper.selectOne(any())).thenReturn(targetVersion);
        when(physicalFileMapper.selectById(100L)).thenReturn(oldPhysical);
        when(physicalFileMapper.selectById(200L)).thenReturn(currentPhysical);
        when(physicalFileMapper.selectBySha256ForUpdate(oldSha)).thenReturn(oldPhysical);
        when(fileMapper.compareAndSwapPhysicalFile(eq(fileId), eq(userId), eq(200L), eq(100L), any()))
                .thenReturn(1);
        when(physicalFileMapper.selectByIdForUpdate(200L)).thenReturn(currentPhysical);
        when(fileMapper.findAnyIdByPhysicalFileIdForUpdate(200L)).thenReturn(null);
        when(fileVersionMapper.findAnyIdByPhysicalFileIdForUpdate(200L)).thenReturn(1L);

        FileVersionService.UpdateContentResult res =
                service.restoreFileVersion(userId, fileId, versionId, currentSha);

        assertThat(res.sha256()).isEqualTo(oldSha);
        assertThat(res.size()).isEqualTo(40L);
        verify(userMapper).decrementQuotaSafely(eq(userId), eq(60L));
        verify(fileVersionMapper).insert(any(FileVersionEntity.class));
        verify(metadataCache).evict(fileId);
        verify(quotaGuard).evict(userId);
    }

    @Test
    void shouldCleanupUnreferencedOldPhysicalFileWhenUpdatingWithoutCreatingVersion() throws Exception {
        long userId = 1L;
        long fileId = 10L;
        String oldSha = "2".repeat(64);
        byte[] newBytes = "second-draft".getBytes(StandardCharsets.UTF_8);

        FileEntity file = new FileEntity();
        file.setId(fileId);
        file.setUserId(userId);
        file.setName("draft.md");
        file.setPhysicalFileId(150L);
        file.setDeletionKey("");

        PhysicalFileEntity transientOld = new PhysicalFileEntity();
        transientOld.setId(150L);
        transientOld.setSha256(oldSha);
        transientOld.setSize(8L);
        transientOld.setStorageKey("blobs/22/transient-old");

        when(fileMapper.selectOne(any())).thenReturn(file);
        when(fileMapper.selectActiveForUpdate(userId, fileId)).thenReturn(file);
        when(physicalFileMapper.selectById(150L)).thenReturn(transientOld);
        when(physicalFileMapper.selectOne(any())).thenReturn(null);
        when(physicalFileMapper.selectBySha256ForUpdate(anyString())).thenReturn(null);
        when(storageClient.put(anyString(), any())).thenReturn((long) newBytes.length);
        when(userMapper.incrementQuotaIfEnough(userId, newBytes.length - 8L)).thenReturn(1);
        doAnswer(inv -> {
            PhysicalFileEntity p = inv.getArgument(0);
            p.setId(250L);
            return 1;
        }).when(physicalFileMapper).insert(any(PhysicalFileEntity.class));
        when(fileMapper.compareAndSwapPhysicalFile(eq(fileId), eq(userId), eq(150L), eq(250L), any()))
                .thenReturn(1);
        when(physicalFileMapper.selectByIdForUpdate(150L)).thenReturn(transientOld);
        when(fileMapper.findAnyIdByPhysicalFileIdForUpdate(150L)).thenReturn(null);
        when(fileVersionMapper.findAnyIdByPhysicalFileIdForUpdate(150L)).thenReturn(null);

        service.updateFileContent(userId, fileId, oldSha, newBytes, false);

        verify(physicalFileMapper).deleteById(150L);
        verify(outboxEventWriter).enqueueStorageDelete(eq("blobs/22/transient-old"), eq("content_update_unreferenced:10"));
    }

    @Test
    void shouldRetainOldPhysicalFileWhenStillReferencedByHistoricalVersion() throws Exception {
        long userId = 1L;
        long fileId = 10L;
        String oldSha = "3".repeat(64);
        byte[] newBytes = "third-draft".getBytes(StandardCharsets.UTF_8);

        FileEntity file = new FileEntity();
        file.setId(fileId);
        file.setUserId(userId);
        file.setName("draft.md");
        file.setPhysicalFileId(160L);
        file.setDeletionKey("");

        PhysicalFileEntity snapshotOld = new PhysicalFileEntity();
        snapshotOld.setId(160L);
        snapshotOld.setSha256(oldSha);
        snapshotOld.setSize(8L);
        snapshotOld.setStorageKey("blobs/33/snapshot-old");

        when(fileMapper.selectOne(any())).thenReturn(file);
        when(fileMapper.selectActiveForUpdate(userId, fileId)).thenReturn(file);
        when(physicalFileMapper.selectById(160L)).thenReturn(snapshotOld);
        when(physicalFileMapper.selectOne(any())).thenReturn(null);
        when(physicalFileMapper.selectBySha256ForUpdate(anyString())).thenReturn(null);
        when(storageClient.put(anyString(), any())).thenReturn((long) newBytes.length);
        when(userMapper.incrementQuotaIfEnough(userId, newBytes.length - 8L)).thenReturn(1);
        doAnswer(inv -> {
            PhysicalFileEntity p = inv.getArgument(0);
            p.setId(260L);
            return 1;
        }).when(physicalFileMapper).insert(any(PhysicalFileEntity.class));
        when(fileMapper.compareAndSwapPhysicalFile(eq(fileId), eq(userId), eq(160L), eq(260L), any()))
                .thenReturn(1);
        when(physicalFileMapper.selectByIdForUpdate(160L)).thenReturn(snapshotOld);
        when(fileMapper.findAnyIdByPhysicalFileIdForUpdate(160L)).thenReturn(null);
        when(fileVersionMapper.findAnyIdByPhysicalFileIdForUpdate(160L)).thenReturn(77L);

        service.updateFileContent(userId, fileId, oldSha, newBytes, false);

        verify(physicalFileMapper, never()).deleteById(160L);
        verify(outboxEventWriter, never()).enqueueStorageDelete(eq("blobs/33/snapshot-old"), anyString());
    }
}
