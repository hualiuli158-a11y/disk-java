package com.disk.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.disk.common.concurrency.RedisQuotaGuard;
import com.disk.common.concurrency.RedisUploadConcurrencyGuard;
import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.cache.FileMetadataCache;
import com.disk.core.config.DiskProperties;
import com.disk.core.entity.FileEntity;
import com.disk.core.entity.FileVersionEntity;
import com.disk.core.entity.PhysicalFileEntity;
import com.disk.core.entity.UserEntity;
import com.disk.core.exception.PhysicalObjectEvictedException;
import com.disk.core.mapper.FileMapper;
import com.disk.core.mapper.FileVersionMapper;
import com.disk.core.mapper.PhysicalFileMapper;
import com.disk.core.mapper.UserMapper;
import com.disk.core.observability.DiskMetrics;
import com.disk.core.outbox.OutboxEventWriter;
import com.disk.core.tx.DeadlockRetryExecutor;
import com.disk.storage.ObjectStorageClient;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * 核心文件服务：
 * 1. 分布式上传并发准入限流（Redis ZSET 独立租约 + Lua）
 * 2. 分布式配额原子预扣（Redis Lua）+ MySQL 原子条件 UPDATE 兜底
 * 3. 长耗时 I/O（算 SHA-256、gRPC 写入对象存储）放在事务外，使用编程式短事务写元数据
 * 4. 物理块引用与回收通过 physical_files 行级 FOR UPDATE 排他锁串行化，杜绝去重秒传与 GC 并发丢块竞态
 * 5. 纯哈希秒传接入随机分片持有性挑战证明（Proof-of-Possession），防止仅凭 SHA-256 越权挂载他人文件
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileService {

    private final FileMapper fileMapper;
    private final PhysicalFileMapper physicalFileMapper;
    private final FileVersionMapper fileVersionMapper;
    private final UserMapper userMapper;
    private final FolderService folderService;
    private final ObjectStorageClient storageClient;
    private final RedisUploadConcurrencyGuard concurrencyGuard;
    private final RedisQuotaGuard quotaGuard;
    private final FileMetadataCache metadataCache;
    private final DeadlockRetryExecutor deadlockRetryExecutor;
    private final OutboxEventWriter outboxEventWriter;
    private final DiskMetrics diskMetrics;
    private final DiskProperties properties;
    private final InstantUploadChallengeService challengeService;

    public record UploadResult(
            @JsonProperty("id") long fileId,
            @JsonProperty("folder_id") long folderId,
            String name,
            long size,
            String sha256,
            @JsonProperty("instant_upload") boolean instantUpload
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InstantUploadDecision(
            boolean hit,
            @JsonProperty("challenge_required") Boolean challengeRequired,
            InstantUploadChallengeService.ChallengeView challenge,
            UploadResult file
    ) {
        public static InstantUploadDecision miss() {
            return new InstantUploadDecision(false, null, null, null);
        }

        public static InstantUploadDecision challenge(InstantUploadChallengeService.ChallengeView view) {
            return new InstantUploadDecision(false, Boolean.TRUE, view, null);
        }

        public static InstantUploadDecision hit(UploadResult file) {
            return new InstantUploadDecision(true, null, null, file);
        }
    }

    private record CommitFileOutcome(FileEntity file, String committedStorageKey) {}

    public UploadResult upload(long userId, long folderId, MultipartFile multipartFile) {
        if (multipartFile == null || multipartFile.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "上传文件不能为空");
        }
        String fileName = normalizeFileName(multipartFile.getOriginalFilename());
        long declaredSize = multipartFile.getSize();
        if (declaredSize > properties.getUpload().getMaxFileBytes()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文件大小超过系统限制");
        }

        // 1. 分布式并发上传 ZSET 租约准入（超过单用户/全局并发上限直接 429）
        String uploadPermit = concurrencyGuard.acquire(userId);
        boolean quotaReserved = false;
        Path tempFile = null;
        String newlyStoredKey = null;

        try {
            // 2. 预校验目录归属与同名冲突
            folderService.requireActiveFolder(userId, folderId);
            assertNoFileConflict(userId, folderId, fileName, null);

            UserEntity user = userMapper.selectById(userId);
            if (user == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "用户不存在");
            }

            // 3. Redis Lua 原子预扣配额
            quotaReserved = quotaGuard.reserve(userId, declaredSize, user.getQuotaLimit(), user::getUsedQuota);

            // 4. 边读边落临时文件并计算 SHA-256（事务外执行）
            tempFile = Files.createTempFile("disk-upload-", ".tmp");
            String sha256 = copyAndComputeSha256(multipartFile, tempFile);
            long actualSize = Files.size(tempFile);

            // 5. 内容去重检查；若进入短事务加锁前旧物理块恰好被并发 GC 删除，则自动回退写入全新物理块
            PhysicalFileEntity existingPhysical = physicalFileMapper.selectOne(
                    new LambdaQueryWrapper<PhysicalFileEntity>().eq(PhysicalFileEntity::getSha256, sha256));
            boolean forceWriteBlob = (existingPhysical == null);

            for (int attempt = 0; attempt < 2; attempt++) {
                boolean instant = !forceWriteBlob && (existingPhysical != null);
                String storageKeyToUse;
                boolean hasFreshBlob;
                if (!instant) {
                    storageKeyToUse = "blobs/" + sha256.substring(0, 2) + "/" + sha256 + "-" + UUID.randomUUID();
                    long putStart = System.nanoTime();
                    try (InputStream in = Files.newInputStream(tempFile)) {
                        storageClient.put(storageKeyToUse, in);
                    } finally {
                        diskMetrics.recordStoragePutDuration(System.nanoTime() - putStart);
                    }
                    newlyStoredKey = storageKeyToUse;
                    hasFreshBlob = true;
                } else {
                    storageKeyToUse = existingPhysical.getStorageKey();
                    hasFreshBlob = false;
                }

                try {
                    final String finalStorageKey = storageKeyToUse;
                    final long finalSize = actualSize;
                    final boolean finalHasFreshBlob = hasFreshBlob;
                    CommitFileOutcome outcome = deadlockRetryExecutor.execute(() ->
                            commitFileMetadata(userId, folderId, fileName, sha256, finalSize, finalStorageKey, finalHasFreshBlob)
                    );
                    if (outcome == null || outcome.file() == null) {
                        throw new BizException(ErrorCode.INTERNAL_ERROR, "文件元数据提交失败");
                    }
                    if (newlyStoredKey != null && !newlyStoredKey.equals(outcome.committedStorageKey())) {
                        deleteOrEnqueueCompensation(newlyStoredKey, "upload_concurrent_dedup");
                    }
                    newlyStoredKey = null;
                    quotaReserved = false;
                    diskMetrics.recordUpload(true, instant);
                    return new UploadResult(outcome.file().getId(), folderId, fileName, actualSize, sha256, instant);
                } catch (PhysicalObjectEvictedException evicted) {
                    // 预检命中的物理块刚被并发删除，下一轮写入全新物理对象 Key，杜绝指向已失效旧 Key
                    forceWriteBlob = true;
                }
            }
            throw new BizException(ErrorCode.CONFLICT, "并发上传繁忙，请重试");
        } catch (BizException e) {
            diskMetrics.recordUpload(false, false);
            compensateFailure(userId, declaredSize, quotaReserved, newlyStoredKey);
            throw e;
        } catch (IOException e) {
            diskMetrics.recordUpload(false, false);
            compensateFailure(userId, declaredSize, quotaReserved, newlyStoredKey);
            throw new BizException(ErrorCode.STORAGE_ERROR, "写入对象存储失败: " + e.getMessage());
        } catch (RuntimeException e) {
            diskMetrics.recordUpload(false, false);
            compensateFailure(userId, declaredSize, quotaReserved, newlyStoredKey);
            throw e;
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                }
            }
            concurrencyGuard.release(userId, uploadPermit);
        }
    }

    /**
     * 带随机分片持有性挑战证明（PoP）的安全秒传：
     * - 未携带 challengeToken 时：若物理块存在则签发随机区间挑战，不存在则返回 miss；
     * - 携带 challengeToken + proofSha256 时：校验客户端确实持有对应物理分片字节后，加行锁完成秒传落库。
     */
    public InstantUploadDecision probeOrCompleteInstantUpload(long userId, long folderId, String rawFileName,
                                                              String rawSha256, String challengeToken, String proofSha256) {
        challengeService.assertInstantProbeRateLimit(userId);
        String fileName = normalizeFileName(rawFileName);
        if (rawSha256 == null || !rawSha256.trim().matches("^[0-9a-fA-F]{64}$")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "非法的 SHA-256 摘要");
        }
        String sha256 = rawSha256.trim().toLowerCase();
        folderService.requireActiveFolder(userId, folderId);
        assertNoFileConflict(userId, folderId, fileName, null);

        PhysicalFileEntity physical = physicalFileMapper.selectOne(
                new LambdaQueryWrapper<PhysicalFileEntity>().eq(PhysicalFileEntity::getSha256, sha256));
        if (physical == null) {
            return InstantUploadDecision.miss();
        }

        if (challengeToken == null || challengeToken.isBlank()) {
            InstantUploadChallengeService.ChallengeView view =
                    challengeService.issueChallenge(userId, sha256, physical.getSize());
            return InstantUploadDecision.challenge(view);
        }

        challengeService.verifyChallengeProof(
                userId, sha256, physical.getStorageKey(), challengeToken, proofSha256);

        CommitFileOutcome outcome;
        try {
            outcome = deadlockRetryExecutor.execute(() ->
                    commitFileMetadata(userId, folderId, fileName, physical.getSha256(),
                            physical.getSize(), physical.getStorageKey(), false)
            );
            if (outcome == null || outcome.file() == null) {
                throw new BizException(ErrorCode.INTERNAL_ERROR, "文件元数据提交失败");
            }
        } catch (PhysicalObjectEvictedException evicted) {
            // 挑战校验期间该物理块恰好被最后引用方彻底删除，安全回退为未命中让前端上传完整字节流
            return InstantUploadDecision.miss();
        } catch (RuntimeException ex) {
            diskMetrics.recordUpload(false, true);
            throw ex;
        }

        quotaGuard.evict(userId);
        diskMetrics.recordUpload(true, true);
        return InstantUploadDecision.hit(new UploadResult(
                outcome.file().getId(), folderId, fileName, physical.getSize(), physical.getSha256(), true));
    }

    public FileMetadataCache.FileDownloadMeta getDownloadMeta(long userId, long fileId) {
        FileMetadataCache.FileDownloadMeta meta = metadataCache.getOrLoad(fileId, () -> loadDownloadMetaFromDb(fileId))
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "文件不存在"));
        if (meta.userId() != userId) {
            throw new BizException(ErrorCode.FORBIDDEN, "无权下载该文件");
        }
        return meta;
    }

    public long streamDownload(FileMetadataCache.FileDownloadMeta meta, OutputStream outputStream) {
        try {
            return storageClient.get(meta.storageKey(), outputStream);
        } catch (IOException e) {
            throw new BizException(ErrorCode.STORAGE_ERROR, "读取对象存储失败: " + e.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public FileEntity renameFile(long userId, long fileId, String rawNewName) {
        String newName = normalizeFileName(rawNewName);
        FileEntity file = requireActiveFile(userId, fileId);
        assertNoFileConflict(userId, file.getFolderId(), newName, fileId);
        file.setName(newName);
        file.setUpdatedAt(LocalDateTime.now());
        fileMapper.updateById(file);
        metadataCache.evictAfterCommit(fileId);
        return file;
    }

    @Transactional(rollbackFor = Exception.class)
    public FileEntity moveFile(long userId, long fileId, long targetFolderId) {
        FileEntity file = requireActiveFile(userId, fileId);
        folderService.requireActiveFolder(userId, targetFolderId);
        if (!file.getFolderId().equals(targetFolderId)) {
            assertNoFileConflict(userId, targetFolderId, file.getName(), fileId);
            file.setFolderId(targetFolderId);
            file.setUpdatedAt(LocalDateTime.now());
            fileMapper.updateById(file);
            metadataCache.evictAfterCommit(fileId);
        }
        return file;
    }

    private CommitFileOutcome commitFileMetadata(long userId, long folderId, String fileName,
                                                 String sha256, long size, String storageKey,
                                                 boolean hasFreshBlob) {
        // 1. 获取并排他锁定 physical_files 行（与物理回收路径串行化；若无新上传块且行已不存在，严禁以旧 Key 重插！）
        LocalDateTime now = LocalDateTime.now();
        PhysicalFileEntity physical = physicalFileMapper.selectBySha256ForUpdate(sha256);
        if (physical == null) {
            if (!hasFreshBlob) {
                throw new PhysicalObjectEvictedException(sha256);
            }
            PhysicalFileEntity toInsert = new PhysicalFileEntity();
            toInsert.setSha256(sha256);
            toInsert.setSize(size);
            toInsert.setStorageKey(storageKey);
            toInsert.setCreatedAt(now);
            try {
                physicalFileMapper.insert(toInsert);
                physical = toInsert;
            } catch (DuplicateKeyException dup) {
                physical = physicalFileMapper.selectBySha256ForUpdate(sha256);
                if (physical == null) {
                    throw new PhysicalObjectEvictedException(sha256);
                }
            }
        }

        // 2. MySQL 原子条件扣减配额，最终一致性兜底
        int updated = userMapper.incrementQuotaIfEnough(userId, physical.getSize());
        if (updated == 0) {
            throw new BizException(ErrorCode.QUOTA_EXCEEDED, "剩余存储空间不足");
        }

        // 3. 插入逻辑文件记录与初始版本记录
        FileEntity file = new FileEntity();
        file.setUserId(userId);
        file.setFolderId(folderId);
        file.setPhysicalFileId(physical.getId());
        file.setName(fileName);
        file.setDeletionKey("");
        file.setCreatedAt(now);
        file.setUpdatedAt(now);
        try {
            fileMapper.insert(file);
        } catch (DuplicateKeyException dup) {
            throw new BizException(ErrorCode.CONFLICT, "目标目录下已存在同名文件: " + fileName);
        }

        FileVersionEntity version = new FileVersionEntity();
        version.setFileId(file.getId());
        version.setPhysicalFileId(physical.getId());
        version.setSource("upload");
        version.setCreatedAt(now);
        fileVersionMapper.insert(version);
        return new CommitFileOutcome(file, physical.getStorageKey());
    }

    private Optional<FileMetadataCache.FileDownloadMeta> loadDownloadMetaFromDb(long fileId) {
        FileEntity file = fileMapper.selectOne(new LambdaQueryWrapper<FileEntity>()
                .eq(FileEntity::getId, fileId)
                .eq(FileEntity::getDeletionKey, ""));
        if (file == null) {
            return Optional.empty();
        }
        PhysicalFileEntity physical = physicalFileMapper.selectById(file.getPhysicalFileId());
        if (physical == null) {
            return Optional.empty();
        }
        return Optional.of(new FileMetadataCache.FileDownloadMeta(
                file.getId(),
                file.getUserId(),
                file.getName(),
                physical.getStorageKey(),
                physical.getSha256(),
                physical.getSize(),
                file.getUpdatedAt() != null ? file.getUpdatedAt() : file.getCreatedAt()
        ));
    }

    private FileEntity requireActiveFile(long userId, long fileId) {
        FileEntity file = fileMapper.selectOne(new LambdaQueryWrapper<FileEntity>()
                .eq(FileEntity::getId, fileId)
                .eq(FileEntity::getUserId, userId)
                .eq(FileEntity::getDeletionKey, ""));
        if (file == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "文件不存在或无权限访问");
        }
        return file;
    }

    private void assertNoFileConflict(long userId, long folderId, String fileName, Long excludeId) {
        LambdaQueryWrapper<FileEntity> wrapper = new LambdaQueryWrapper<FileEntity>()
                .eq(FileEntity::getUserId, userId)
                .eq(FileEntity::getFolderId, folderId)
                .eq(FileEntity::getName, fileName)
                .eq(FileEntity::getDeletionKey, "");
        if (excludeId != null) {
            wrapper.ne(FileEntity::getId, excludeId);
        }
        Long count = fileMapper.selectCount(wrapper);
        if (count != null && count > 0) {
            throw new BizException(ErrorCode.CONFLICT, "目标目录下已存在同名文件: " + fileName);
        }
    }

    private void compensateFailure(long userId, long declaredSize, boolean quotaReserved, String newlyStoredKey) {
        quotaGuard.rollback(userId, declaredSize, quotaReserved);
        deleteOrEnqueueCompensation(newlyStoredKey, "upload_tx_compensation");
    }

    private void deleteOrEnqueueCompensation(String storageKey, String reason) {
        if (storageKey != null) {
            try {
                storageClient.delete(storageKey);
            } catch (Exception ex) {
                log.warn("Sync compensating delete failed for key={}, falling back to outbox: {}",
                        storageKey, ex.getMessage());
                outboxEventWriter.enqueueStorageDelete(storageKey, reason);
            }
        }
    }

    private String copyAndComputeSha256(MultipartFile multipartFile, Path targetTempFile) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream rawIn = multipartFile.getInputStream();
             DigestInputStream digestIn = new DigestInputStream(rawIn, digest);
             OutputStream out = Files.newOutputStream(targetTempFile)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = digestIn.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private String normalizeFileName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文件名不能为空");
        }
        String trimmed = rawName.trim();
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.equals(".") || trimmed.equals("..")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文件名包含非法字符");
        }
        return trimmed;
    }
}
