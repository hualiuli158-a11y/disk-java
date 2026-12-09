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
import com.disk.core.mapper.FileMapper;
import com.disk.core.mapper.FileVersionMapper;
import com.disk.core.mapper.PhysicalFileMapper;
import com.disk.core.mapper.UserMapper;
import com.disk.core.observability.DiskMetrics;
import com.disk.core.outbox.OutboxEventWriter;
import com.disk.storage.ObjectStorageClient;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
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
 * 1. 分布式上传并发准入限流（Redis Lua）
 * 2. 分布式配额原子预扣（Redis Lua）+ MySQL 原子条件 UPDATE 兜底
 * 3. 长耗时 I/O（算 SHA-256、gRPC 写入对象存储）放在事务外，使用编程式短事务写元数据，避免长时间占用数据库连接池
 * 4. 事务失败自动补偿清理新写入的物理对象并回滚 Redis 预扣配额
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
    private final TransactionTemplate transactionTemplate;
    private final OutboxEventWriter outboxEventWriter;
    private final DiskMetrics diskMetrics;
    private final DiskProperties properties;

    public record UploadResult(
            @JsonProperty("id") long fileId,
            @JsonProperty("folder_id") long folderId,
            String name,
            long size,
            String sha256,
            @JsonProperty("instant_upload") boolean instantUpload
    ) {}

    public UploadResult upload(long userId, long folderId, MultipartFile multipartFile) {
        if (multipartFile == null || multipartFile.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "上传文件不能为空");
        }
        String fileName = normalizeFileName(multipartFile.getOriginalFilename());
        long declaredSize = multipartFile.getSize();
        if (declaredSize > properties.getUpload().getMaxFileBytes()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文件大小超过系统限制");
        }

        // 1. 分布式并发上传准入限流（超过单用户/全局并发上限直接 429）
        boolean slotAcquired = concurrencyGuard.acquire(userId);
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

            // 3. Redis Lua 原子预扣配额（在传输字节流前快速拦截超配额请求）
            quotaReserved = quotaGuard.reserve(userId, declaredSize, user.getQuotaLimit(), user::getUsedQuota);

            // 4. 边读边落临时文件并计算 SHA-256（事务外执行）
            tempFile = Files.createTempFile("disk-upload-", ".tmp");
            String sha256 = copyAndComputeSha256(multipartFile, tempFile);
            long actualSize = Files.size(tempFile);

            // 5. 内容去重检查：若物理文件已存在，直接秒传跳过对象存储写入
            PhysicalFileEntity existingPhysical = physicalFileMapper.selectOne(
                    new LambdaQueryWrapper<PhysicalFileEntity>().eq(PhysicalFileEntity::getSha256, sha256));

            boolean instant = (existingPhysical != null);
            String storageKeyToUse;
            if (!instant) {
                storageKeyToUse = "blobs/" + sha256.substring(0, 2) + "/" + sha256 + "-" + UUID.randomUUID();
                long putStart = System.nanoTime();
                try (InputStream in = Files.newInputStream(tempFile)) {
                    storageClient.put(storageKeyToUse, in);
                } finally {
                    diskMetrics.recordStoragePutDuration(System.nanoTime() - putStart);
                }
                newlyStoredKey = storageKeyToUse;
            } else {
                storageKeyToUse = existingPhysical.getStorageKey();
            }

            // 6. 编程式短事务提交 MySQL 元数据与原子配额扣减
            final String finalStorageKey = storageKeyToUse;
            final long finalSize = actualSize;
            FileEntity createdFile = transactionTemplate.execute(status ->
                    commitFileMetadata(userId, folderId, fileName, sha256, finalSize, finalStorageKey)
            );
            if (createdFile == null) {
                throw new BizException(ErrorCode.INTERNAL_ERROR, "文件元数据提交失败");
            }

            // 事务成功后不再需要补偿删除对象
            newlyStoredKey = null;
            quotaReserved = false;
            diskMetrics.recordUpload(true, instant);

            return new UploadResult(createdFile.getId(), folderId, fileName, actualSize, sha256, instant);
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
            concurrencyGuard.release(userId, slotAcquired);
        }
    }

    /**
     * 纯哈希秒传：前端先计算 SHA-256，命中物理对象库则零流量完成上传。
     */
    public Optional<UploadResult> tryInstantUpload(long userId, long folderId, String rawFileName, String sha256) {
        String fileName = normalizeFileName(rawFileName);
        if (sha256 == null || sha256.length() != 64) {
            throw new BizException(ErrorCode.BAD_REQUEST, "非法的 SHA-256 摘要");
        }
        folderService.requireActiveFolder(userId, folderId);
        assertNoFileConflict(userId, folderId, fileName, null);

        PhysicalFileEntity physical = physicalFileMapper.selectOne(
                new LambdaQueryWrapper<PhysicalFileEntity>().eq(PhysicalFileEntity::getSha256, sha256.toLowerCase()));
        if (physical == null) {
            return Optional.empty();
        }

        FileEntity created;
        try {
            created = transactionTemplate.execute(status ->
                    commitFileMetadata(userId, folderId, fileName, physical.getSha256(), physical.getSize(), physical.getStorageKey())
            );
            if (created == null) {
                throw new BizException(ErrorCode.INTERNAL_ERROR, "文件元数据提交失败");
            }
        } catch (RuntimeException ex) {
            diskMetrics.recordUpload(false, true);
            throw ex;
        }
        quotaGuard.evict(userId);
        diskMetrics.recordUpload(true, true);
        return Optional.of(new UploadResult(created.getId(), folderId, fileName, physical.getSize(), physical.getSha256(), true));
    }

    /**
     * 获取文件下载元数据（走 Caffeine + Redis 二级缓存）。
     */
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

    private FileEntity commitFileMetadata(long userId, long folderId, String fileName,
                                          String sha256, long size, String storageKey) {
        // 1. MySQL 原子条件扣减配额，最终一致性兜底
        int updated = userMapper.incrementQuotaIfEnough(userId, size);
        if (updated == 0) {
            throw new BizException(ErrorCode.QUOTA_EXCEEDED, "剩余存储空间不足");
        }

        // 2. 获取或插入 physical_files（处理并发上传同一 SHA-256 时的唯一键冲突）
        LocalDateTime now = LocalDateTime.now();
        PhysicalFileEntity physical = physicalFileMapper.selectOne(
                new LambdaQueryWrapper<PhysicalFileEntity>().eq(PhysicalFileEntity::getSha256, sha256));
        if (physical == null) {
            PhysicalFileEntity toInsert = new PhysicalFileEntity();
            toInsert.setSha256(sha256);
            toInsert.setSize(size);
            toInsert.setStorageKey(storageKey);
            toInsert.setCreatedAt(now);
            try {
                physicalFileMapper.insert(toInsert);
                physical = toInsert;
            } catch (DuplicateKeyException dup) {
                physical = physicalFileMapper.selectOne(
                        new LambdaQueryWrapper<PhysicalFileEntity>().eq(PhysicalFileEntity::getSha256, sha256));
            }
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
        return file;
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
        if (newlyStoredKey != null) {
            try {
                storageClient.delete(newlyStoredKey);
            } catch (Exception ex) {
                // 同步补偿删除失败时，写入本地消息表交由 MQ 异步重试，防止孤儿对象残留
                log.warn("Sync compensating delete failed for key={}, falling back to outbox: {}",
                        newlyStoredKey, ex.getMessage());
                outboxEventWriter.enqueueStorageDelete(newlyStoredKey, "upload_tx_compensation");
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
