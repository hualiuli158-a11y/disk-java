package com.disk.core.service;

import com.disk.common.concurrency.RedisQuotaGuard;
import com.disk.common.concurrency.RedisUploadConcurrencyGuard;
import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.cache.FileMetadataCache;
import com.disk.core.config.DiskProperties;
import com.disk.core.entity.FileEntity;
import com.disk.core.entity.FolderEntity;
import com.disk.core.entity.PhysicalFileEntity;
import com.disk.core.entity.UserEntity;
import com.disk.core.mapper.FileMapper;
import com.disk.core.mapper.FileVersionMapper;
import com.disk.core.mapper.PhysicalFileMapper;
import com.disk.core.mapper.UserMapper;
import com.disk.core.observability.DiskMetrics;
import com.disk.core.outbox.OutboxEventWriter;
import com.disk.storage.ObjectStorageClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FileServiceTest {

    @Mock private FileMapper fileMapper;
    @Mock private PhysicalFileMapper physicalFileMapper;
    @Mock private FileVersionMapper fileVersionMapper;
    @Mock private UserMapper userMapper;
    @Mock private FolderService folderService;
    @Mock private ObjectStorageClient storageClient;
    @Mock private RedisUploadConcurrencyGuard concurrencyGuard;
    @Mock private RedisQuotaGuard quotaGuard;
    @Mock private FileMetadataCache metadataCache;
    @Mock private TransactionTemplate transactionTemplate;
    @Mock private OutboxEventWriter outboxEventWriter;

    private SimpleMeterRegistry meterRegistry;
    private FileService fileService;

    @BeforeEach
    void setUp() {
        DiskProperties props = new DiskProperties();
        meterRegistry = new SimpleMeterRegistry();
        fileService = new FileService(
                fileMapper, physicalFileMapper, fileVersionMapper, userMapper,
                folderService, storageClient, concurrencyGuard, quotaGuard,
                metadataCache, transactionTemplate, outboxEventWriter,
                new DiskMetrics(meterRegistry), props
        );

        // 让 TransactionTemplate 直接执行回调
        org.mockito.Mockito.lenient().when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
    }

    @Test
    void shouldSkipStoragePutWhenPhysicalFileAlreadyExists() throws Exception {
        long userId = 1L;
        long folderId = 10L;
        byte[] content = "hello-instant-upload".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile multipartFile = new MockMultipartFile("file", "note.txt", "text/plain", content);

        UserEntity user = new UserEntity();
        user.setId(userId);
        user.setUsedQuota(0L);
        user.setQuotaLimit(1024 * 1024L);

        PhysicalFileEntity existing = new PhysicalFileEntity();
        existing.setId(99L);
        existing.setStorageKey("blobs/aa/existing");
        existing.setSize((long) content.length);

        when(concurrencyGuard.acquire(userId)).thenReturn(true);
        when(folderService.requireActiveFolder(userId, folderId)).thenReturn(new FolderEntity());
        when(fileMapper.selectCount(any())).thenReturn(0L);
        when(userMapper.selectById(userId)).thenReturn(user);
        when(quotaGuard.reserve(eq(userId), eq((long) content.length), eq(user.getQuotaLimit()), any())).thenReturn(true);
        when(physicalFileMapper.selectOne(any())).thenReturn(existing);
        when(userMapper.incrementQuotaIfEnough(userId, content.length)).thenReturn(1);
        doAnswer(inv -> {
            FileEntity fe = inv.getArgument(0);
            fe.setId(501L);
            return 1;
        }).when(fileMapper).insert(any(FileEntity.class));

        FileService.UploadResult res = fileService.upload(userId, folderId, multipartFile);

        assertThat(res.instantUpload()).isTrue();
        assertThat(res.fileId()).isEqualTo(501L);
        verify(storageClient, never()).put(anyString(), any());
        verify(concurrencyGuard).release(userId, true);
    }

    @Test
    void shouldCompensateStorageAndQuotaWhenDbTransactionFails() throws Exception {
        long userId = 1L;
        long folderId = 10L;
        byte[] content = "new-binary-content".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile multipartFile = new MockMultipartFile("file", "big.bin", "application/octet-stream", content);

        UserEntity user = new UserEntity();
        user.setId(userId);
        user.setUsedQuota(0L);
        user.setQuotaLimit(1024 * 1024L);

        when(concurrencyGuard.acquire(userId)).thenReturn(true);
        when(folderService.requireActiveFolder(userId, folderId)).thenReturn(new FolderEntity());
        when(fileMapper.selectCount(any())).thenReturn(0L);
        when(userMapper.selectById(userId)).thenReturn(user);
        when(quotaGuard.reserve(eq(userId), eq((long) content.length), eq(user.getQuotaLimit()), any())).thenReturn(true);
        when(physicalFileMapper.selectOne(any())).thenReturn(null);
        when(storageClient.put(anyString(), any())).thenReturn((long) content.length);
        // 模拟并发下 MySQL 最终原子扣配额失败
        when(userMapper.incrementQuotaIfEnough(userId, content.length)).thenReturn(0);

        assertThatThrownBy(() -> fileService.upload(userId, folderId, multipartFile))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.QUOTA_EXCEEDED);

        // 验证失败补偿：删除新写入对象 + 回滚 Redis 配额 + 释放并发名额
        verify(storageClient).delete(anyString());
        verify(quotaGuard).rollback(userId, content.length, true);
        verify(concurrencyGuard).release(userId, true);
    }

    @Test
    void shouldRecordInstantUploadMetricsOnPureHashHit() {
        long userId = 1L;
        long folderId = 10L;
        String sha = "a".repeat(64);

        PhysicalFileEntity existing = new PhysicalFileEntity();
        existing.setId(88L);
        existing.setSha256(sha);
        existing.setSize(256L);
        existing.setStorageKey("blobs/aa/instant");

        when(folderService.requireActiveFolder(userId, folderId)).thenReturn(new FolderEntity());
        when(fileMapper.selectCount(any())).thenReturn(0L);
        when(physicalFileMapper.selectOne(any())).thenReturn(existing);
        when(userMapper.incrementQuotaIfEnough(userId, 256L)).thenReturn(1);
        doAnswer(inv -> {
            FileEntity fe = inv.getArgument(0);
            fe.setId(601L);
            return 1;
        }).when(fileMapper).insert(any(FileEntity.class));

        var res = fileService.tryInstantUpload(userId, folderId, "instant.txt", sha);

        assertThat(res).isPresent();
        assertThat(res.get().instantUpload()).isTrue();
        double count = meterRegistry.counter("disk_upload_total", "result", "success", "instant", "true").count();
        assertThat(count).isEqualTo(1.0);
    }
}
