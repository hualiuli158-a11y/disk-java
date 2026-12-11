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
import com.disk.core.tx.DeadlockRetryExecutor;
import com.disk.storage.ObjectStorageClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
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
    @Mock private StringRedisTemplate redisTemplate;

    private SimpleMeterRegistry meterRegistry;
    private InstantUploadChallengeService challengeService;
    private FileService fileService;

    @BeforeEach
    void setUp() {
        DiskProperties props = new DiskProperties();
        meterRegistry = new SimpleMeterRegistry();
        lenient().when(redisTemplate.opsForValue()).thenThrow(new RedisConnectionFailureException("Offline test"));
        challengeService = new InstantUploadChallengeService(redisTemplate, storageClient, new ObjectMapper());
        fileService = new FileService(
                fileMapper, physicalFileMapper, fileVersionMapper, userMapper,
                folderService, storageClient, concurrencyGuard, quotaGuard,
                metadataCache, new DeadlockRetryExecutor(transactionTemplate), outboxEventWriter,
                new DiskMetrics(meterRegistry), props, challengeService
        );

        lenient().when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
    }

    @Test
    void shouldSkipStoragePutWhenPhysicalFileAlreadyExistsAndLockedInTransaction() throws Exception {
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

        when(concurrencyGuard.acquire(userId)).thenReturn("permit-1");
        when(folderService.requireActiveFolder(userId, folderId)).thenReturn(new FolderEntity());
        when(fileMapper.selectCount(any())).thenReturn(0L);
        when(userMapper.selectById(userId)).thenReturn(user);
        when(quotaGuard.reserve(eq(userId), eq((long) content.length), eq(user.getQuotaLimit()), any())).thenReturn(true);
        when(physicalFileMapper.selectOne(any())).thenReturn(existing);
        when(physicalFileMapper.selectBySha256ForUpdate(anyString())).thenReturn(existing);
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
        verify(concurrencyGuard).release(userId, "permit-1");
    }

    @Test
    void shouldFallbackToFreshStoragePutWhenPrecheckedPhysicalFileEvictedByConcurrentGc() throws Exception {
        long userId = 1L;
        long folderId = 10L;
        byte[] content = "gc-race-file-content".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile multipartFile = new MockMultipartFile("file", "race.txt", "text/plain", content);

        UserEntity user = new UserEntity();
        user.setId(userId);
        user.setUsedQuota(0L);
        user.setQuotaLimit(1024 * 1024L);

        PhysicalFileEntity doomedOld = new PhysicalFileEntity();
        doomedOld.setId(99L);
        doomedOld.setStorageKey("blobs/aa/doomed-old-key");
        doomedOld.setSize((long) content.length);

        when(concurrencyGuard.acquire(userId)).thenReturn("permit-race");
        when(folderService.requireActiveFolder(userId, folderId)).thenReturn(new FolderEntity());
        when(fileMapper.selectCount(any())).thenReturn(0L);
        when(userMapper.selectById(userId)).thenReturn(user);
        when(quotaGuard.reserve(eq(userId), eq((long) content.length), eq(user.getQuotaLimit()), any())).thenReturn(true);
        // 事务外预检看到旧记录，但进入短事务加 FOR UPDATE 锁时旧记录已被并发 GC 删除（返回 null）
        when(physicalFileMapper.selectOne(any())).thenReturn(doomedOld);
        when(physicalFileMapper.selectBySha256ForUpdate(anyString())).thenReturn(null);
        when(storageClient.put(anyString(), any())).thenReturn((long) content.length);
        doAnswer(inv -> {
            PhysicalFileEntity inserted = inv.getArgument(0);
            inserted.setId(202L);
            return 1;
        }).when(physicalFileMapper).insert(any(PhysicalFileEntity.class));
        when(userMapper.incrementQuotaIfEnough(userId, content.length)).thenReturn(1);
        doAnswer(inv -> {
            FileEntity fe = inv.getArgument(0);
            fe.setId(777L);
            return 1;
        }).when(fileMapper).insert(any(FileEntity.class));

        FileService.UploadResult res = fileService.upload(userId, folderId, multipartFile);

        assertThat(res.instantUpload()).isFalse();
        assertThat(res.fileId()).isEqualTo(777L);
        // 验证绝未复用已被标记删除的 doomed-old-key，而是写入了全新 storageKey！
        ArgumentCaptor<PhysicalFileEntity> physCaptor = ArgumentCaptor.forClass(PhysicalFileEntity.class);
        verify(physicalFileMapper).insert(physCaptor.capture());
        assertThat(physCaptor.getValue().getStorageKey()).isNotEqualTo("blobs/aa/doomed-old-key");
        verify(storageClient).put(eq(physCaptor.getValue().getStorageKey()), any());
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

        when(concurrencyGuard.acquire(userId)).thenReturn("permit-2");
        when(folderService.requireActiveFolder(userId, folderId)).thenReturn(new FolderEntity());
        when(fileMapper.selectCount(any())).thenReturn(0L);
        when(userMapper.selectById(userId)).thenReturn(user);
        when(quotaGuard.reserve(eq(userId), eq((long) content.length), eq(user.getQuotaLimit()), any())).thenReturn(true);
        when(physicalFileMapper.selectOne(any())).thenReturn(null);
        when(physicalFileMapper.selectBySha256ForUpdate(anyString())).thenReturn(null);
        doAnswer(inv -> {
            PhysicalFileEntity p = inv.getArgument(0);
            p.setId(300L);
            return 1;
        }).when(physicalFileMapper).insert(any(PhysicalFileEntity.class));
        when(storageClient.put(anyString(), any())).thenReturn((long) content.length);
        when(userMapper.incrementQuotaIfEnough(userId, content.length)).thenReturn(0);

        assertThatThrownBy(() -> fileService.upload(userId, folderId, multipartFile))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.QUOTA_EXCEEDED);

        verify(storageClient).delete(anyString());
        verify(quotaGuard).rollback(userId, content.length, true);
        verify(concurrencyGuard).release(userId, "permit-2");
    }

    @Test
    void shouldEnforceProofOfPossessionChallengeAndBlockHashOnlyInstantUploadAttack() throws Exception {
        long userId = 1L;
        long folderId = 10L;
        byte[] rawContent = "confidential-document-bytes-owned-by-another-user".getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawContent));

        PhysicalFileEntity existing = new PhysicalFileEntity();
        existing.setId(88L);
        existing.setSha256(sha);
        existing.setSize((long) rawContent.length);
        existing.setStorageKey("blobs/aa/secret");

        when(folderService.requireActiveFolder(userId, folderId)).thenReturn(new FolderEntity());
        when(fileMapper.selectCount(any())).thenReturn(0L);
        when(physicalFileMapper.selectOne(any())).thenReturn(existing);

        // 1. 仅提交 SHA-256（无证明）：绝不允许直接命中，必须返回一次性随机区间挑战
        FileService.InstantUploadDecision step1 =
                fileService.probeOrCompleteInstantUpload(userId, folderId, "stolen.txt", sha, null, null);
        assertThat(step1.hit()).isFalse();
        assertThat(step1.challengeRequired()).isTrue();
        assertThat(step1.challenge()).isNotNull();

        // 2. 攻击者不知道文件真实字节，伪造错误 proof_sha256 -> 返回 403 FORBIDDEN（且该一次性 token 立即作废）
        when(storageClient.getRange(eq("blobs/aa/secret"), anyLong(), anyInt())).thenAnswer(inv -> {
            int off = ((Long) inv.getArgument(1)).intValue();
            int len = inv.getArgument(2);
            byte[] slice = new byte[len];
            System.arraycopy(rawContent, off, slice, 0, len);
            return slice;
        });

        assertThatThrownBy(() -> fileService.probeOrCompleteInstantUpload(
                userId, folderId, "stolen.txt", sha, step1.challenge().token(), "0".repeat(64)))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.FORBIDDEN);

        // 3. 合法持有者重新获取挑战并计算真实切片证明 -> 秒传成功并记录监控指标
        FileService.InstantUploadDecision step2 =
                fileService.probeOrCompleteInstantUpload(userId, folderId, "owned.txt", sha, null, null);
        var ch = step2.challenge();
        byte[] slice = new byte[ch.length()];
        System.arraycopy(rawContent, (int) ch.offset(), slice, 0, ch.length());
        String validProof = InstantUploadChallengeService.computeProofHex(ch.nonce(), slice);

        when(physicalFileMapper.selectBySha256ForUpdate(sha)).thenReturn(existing);
        when(userMapper.incrementQuotaIfEnough(userId, rawContent.length)).thenReturn(1);
        doAnswer(inv -> {
            FileEntity fe = inv.getArgument(0);
            fe.setId(601L);
            return 1;
        }).when(fileMapper).insert(any(FileEntity.class));

        FileService.InstantUploadDecision completed = fileService.probeOrCompleteInstantUpload(
                userId, folderId, "owned.txt", sha, ch.token(), validProof);
        assertThat(completed.hit()).isTrue();
        assertThat(completed.file().instantUpload()).isTrue();
        assertThat(meterRegistry.counter("disk_upload_total", "result", "success", "instant", "true").count())
                .isEqualTo(1.0);

        // 4. 重放同一个已消费的 challenge token + validProof -> 必须拒绝（防重放）
        assertThatThrownBy(() -> fileService.probeOrCompleteInstantUpload(
                userId, folderId, "replay.txt", sha, ch.token(), validProof))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.FORBIDDEN);

        // 5. 验证超大文件（100 MiB）的挑战区间严格收敛在前 1 MiB 以内，阻断流式空读放大
        var largeChallenge = challengeService.issueChallenge(userId, sha, 100L * 1024 * 1024);
        assertThat(largeChallenge.offset() + largeChallenge.length())
                .isLessThanOrEqualTo(InstantUploadChallengeService.MAX_CHALLENGE_PREFIX_BYTES);
    }
}
