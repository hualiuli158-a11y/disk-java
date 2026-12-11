package com.disk.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.disk.common.concurrency.RedisQuotaGuard;
import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.cache.FileMetadataCache;
import com.disk.core.entity.FileEntity;
import com.disk.core.entity.FileVersionEntity;
import com.disk.core.entity.PhysicalFileEntity;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 文件正文在线更新与历史版本管理服务：
 * - PUT /api/files/{id}/content（SELECT ... FOR UPDATE 当前读 + CAS 条件更新强乐观锁 + UTF-8 校验 + 可选版本快照）
 * - GET /api/files/{id}/versions
 * - GET /api/files/{id}/versions/{version_id}/download
 * - POST /api/files/{id}/versions/{version_id}/restore（If-Match 强乐观锁回滚）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileVersionService {

    public static final long MAX_EDITABLE_TEXT_BYTES = 2L * 1024 * 1024; // 2 MiB

    private final FileMapper fileMapper;
    private final FileVersionMapper fileVersionMapper;
    private final PhysicalFileMapper physicalFileMapper;
    private final UserMapper userMapper;
    private final ObjectStorageClient storageClient;
    private final FileMetadataCache metadataCache;
    private final RedisQuotaGuard quotaGuard;
    private final OutboxEventWriter outboxEventWriter;
    private final DeadlockRetryExecutor deadlockRetryExecutor;

    public record FileVersionItem(
            long id,
            long size,
            String sha256,
            String source,
            @JsonProperty("restored_from_version_id")
            @JsonInclude(JsonInclude.Include.NON_NULL)
            Long restoredFromVersionId,
            @JsonProperty("created_at")
            LocalDateTime createdAt,
            boolean current
    ) {}

    public record UpdateContentResult(
            long id,
            String name,
            long size,
            String sha256,
            @JsonProperty("updated_at")
            LocalDateTime updatedAt
    ) {}

    public record VersionDownloadMeta(
            long fileId,
            long versionId,
            String name,
            String storageKey,
            String sha256,
            long size,
            LocalDateTime updatedAt
    ) {}

    public String parseStrongSha256Etag(String ifMatchHeader) {
        if (ifMatchHeader == null || ifMatchHeader.isBlank()) {
            throw new BizException(ErrorCode.PRECONDITION_REQUIRED, "缺少 If-Match 版本前置条件");
        }
        String trimmed = ifMatchHeader.trim();
        if (trimmed.startsWith("W/") || trimmed.length() < 2 || !trimmed.startsWith("\"") || !trimmed.endsWith("\"")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "If-Match 必须为合法的强 ETag");
        }
        String sha256 = trimmed.substring(1, trimmed.length() - 1).trim().toLowerCase();
        if (!sha256.matches("^[0-9a-f]{64}$")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "If-Match 中的 SHA-256 格式不合法");
        }
        return sha256;
    }

    /**
     * 更新文本文件正文内容（带 If-Match 乐观锁校验，且严防与物理块 GC 产生并发竞态）。
     */
    public UpdateContentResult updateFileContent(long userId, long fileId, String expectedSha256,
                                                 byte[] contentBytes, boolean createVersion) {
        if (contentBytes.length > MAX_EDITABLE_TEXT_BYTES) {
            throw new BizException(ErrorCode.PAYLOAD_TOO_LARGE, "正文超过最大可编辑限制 (2 MiB)");
        }
        validateUtf8(contentBytes);

        // 事务外先快速预检一次，拦截明显的过时版本避免无谓写入对象存储
        FileEntity preCheckFile = requireActiveFile(userId, fileId);
        PhysicalFileEntity preCheckPhysical = physicalFileMapper.selectById(preCheckFile.getPhysicalFileId());
        if (preCheckPhysical == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "文件物理对象不存在");
        }
        if (!preCheckPhysical.getSha256().equalsIgnoreCase(expectedSha256)) {
            throw new BizException(ErrorCode.PRECONDITION_FAILED, "文件已被其他操作修改，请刷新后重试");
        }

        String newSha256 = computeSha256(contentBytes);
        long newSize = contentBytes.length;

        PhysicalFileEntity existingPhysical = physicalFileMapper.selectOne(
                new LambdaQueryWrapper<PhysicalFileEntity>().eq(PhysicalFileEntity::getSha256, newSha256));
        boolean forceWriteBlob = (existingPhysical == null);

        for (int attempt = 0; attempt < 2; attempt++) {
            String newlyStoredKey = null;
            String storageKeyToUse;
            boolean hasFreshBlob;
            if (!forceWriteBlob && existingPhysical != null) {
                storageKeyToUse = existingPhysical.getStorageKey();
                hasFreshBlob = false;
            } else {
                storageKeyToUse = "blobs/" + newSha256.substring(0, 2) + "/" + newSha256 + "-" + UUID.randomUUID();
                try (ByteArrayInputStream in = new ByteArrayInputStream(contentBytes)) {
                    storageClient.put(storageKeyToUse, in);
                } catch (IOException e) {
                    throw new BizException(ErrorCode.STORAGE_ERROR, "写入对象存储失败: " + e.getMessage());
                }
                newlyStoredKey = storageKeyToUse;
                hasFreshBlob = true;
            }

            try {
                final String finalStorageKey = storageKeyToUse;
                final boolean finalHasFreshBlob = hasFreshBlob;
                final Long knownTargetId = (!finalHasFreshBlob && existingPhysical != null) ? existingPhysical.getId() : null;
                CommitOutcome outcome = deadlockRetryExecutor.execute(() ->
                        commitContentUpdate(userId, fileId, expectedSha256, newSha256, newSize,
                                finalStorageKey, finalHasFreshBlob, knownTargetId, createVersion, "edit", null)
                );
                if (outcome == null) {
                    throw new BizException(ErrorCode.INTERNAL_ERROR, "文件内容更新提交失败");
                }
                // 若并发上传同一新内容导致复用了他人刚插入的 storageKey，清理本次多余写入的副本
                if (newlyStoredKey != null && !newlyStoredKey.equals(outcome.committedStorageKey())) {
                    compensateNewlyStoredObject(newlyStoredKey);
                }
                newlyStoredKey = null;
                metadataCache.evict(fileId);
                quotaGuard.evict(userId);
                return outcome.result();
            } catch (PhysicalObjectEvictedException evicted) {
                // 预检命中的物理块在加锁前恰好被并发 GC 回收：下一轮循环强制写入全新物理块，绝不复用旧 storageKey
                forceWriteBlob = true;
            } catch (RuntimeException ex) {
                compensateNewlyStoredObject(newlyStoredKey);
                throw ex;
            }
        }
        throw new BizException(ErrorCode.CONFLICT, "并发写入繁忙，请重试");
    }

    public List<FileVersionItem> listFileVersions(long userId, long fileId) {
        FileEntity file = requireActiveFile(userId, fileId);
        List<FileVersionEntity> versions = fileVersionMapper.selectList(
                new LambdaQueryWrapper<FileVersionEntity>()
                        .eq(FileVersionEntity::getFileId, fileId)
                        .orderByDesc(FileVersionEntity::getId)
        );
        if (versions.isEmpty()) {
            return List.of();
        }

        Set<Long> physicalIds = versions.stream()
                .map(FileVersionEntity::getPhysicalFileId)
                .collect(Collectors.toSet());
        Map<Long, PhysicalFileEntity> physicalMap = physicalFileMapper.selectBatchIds(physicalIds).stream()
                .collect(Collectors.toMap(PhysicalFileEntity::getId, Function.identity()));

        List<FileVersionItem> items = new ArrayList<>(versions.size());
        boolean currentMarked = false;
        for (FileVersionEntity v : versions) {
            PhysicalFileEntity physical = physicalMap.get(v.getPhysicalFileId());
            if (physical == null) {
                continue;
            }
            boolean isCurrent = !currentMarked && v.getPhysicalFileId().equals(file.getPhysicalFileId());
            if (isCurrent) {
                currentMarked = true;
            }
            items.add(new FileVersionItem(
                    v.getId(),
                    physical.getSize(),
                    physical.getSha256(),
                    v.getSource(),
                    v.getRestoredFromVersionId(),
                    v.getCreatedAt(),
                    isCurrent
            ));
        }
        return items;
    }

    public VersionDownloadMeta getVersionDownloadMeta(long userId, long fileId, long versionId) {
        FileEntity file = requireActiveFile(userId, fileId);
        FileVersionEntity version = requireFileVersion(fileId, versionId);
        PhysicalFileEntity physical = physicalFileMapper.selectById(version.getPhysicalFileId());
        if (physical == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "历史版本物理对象不存在");
        }
        return new VersionDownloadMeta(
                file.getId(),
                version.getId(),
                file.getName(),
                physical.getStorageKey(),
                physical.getSha256(),
                physical.getSize(),
                version.getCreatedAt() != null ? version.getCreatedAt() : file.getUpdatedAt()
        );
    }

    public long streamVersionDownload(VersionDownloadMeta meta, OutputStream outputStream) {
        try {
            return storageClient.get(meta.storageKey(), outputStream);
        } catch (IOException e) {
            throw new BizException(ErrorCode.STORAGE_ERROR, "读取历史版本对象失败: " + e.getMessage());
        }
    }

    public UpdateContentResult restoreFileVersion(long userId, long fileId, long versionId, String expectedSha256) {
        requireActiveFile(userId, fileId);
        FileVersionEntity targetVersion = requireFileVersion(fileId, versionId);
        PhysicalFileEntity targetPhysical = physicalFileMapper.selectById(targetVersion.getPhysicalFileId());
        if (targetPhysical == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "历史版本物理对象不存在");
        }

        CommitOutcome outcome = deadlockRetryExecutor.execute(() ->
                commitContentUpdate(userId, fileId, expectedSha256,
                        targetPhysical.getSha256(), targetPhysical.getSize(), targetPhysical.getStorageKey(),
                        false, targetPhysical.getId(), true, "restore", versionId)
        );
        if (outcome == null) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "历史版本恢复提交失败");
        }
        metadataCache.evict(fileId);
        quotaGuard.evict(userId);
        return outcome.result();
    }

    private record CommitOutcome(UpdateContentResult result, String committedStorageKey) {}

    private CommitOutcome commitContentUpdate(long userId, long fileId, String expectedSha256,
                                              String newSha256, long newSize, String storageKey,
                                              boolean hasFreshBlob, Long expectedTargetPhysicalId,
                                              boolean createVersion, String versionSource,
                                              Long restoredFromVersionId) {
        // 1. 当前读加行级排他锁，消除 MySQL RR 隔离级别下快照读并发覆盖漏洞
        FileEntity lockedFile = fileMapper.selectActiveForUpdate(userId, fileId);
        if (lockedFile == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "文件不存在或无权限访问");
        }
        PhysicalFileEntity oldPhysical = physicalFileMapper.selectById(lockedFile.getPhysicalFileId());
        if (oldPhysical == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "文件物理对象不存在");
        }
        if (!oldPhysical.getSha256().equalsIgnoreCase(expectedSha256)) {
            throw new BizException(ErrorCode.PRECONDITION_FAILED, "文件已被其他操作修改，请刷新后重试");
        }

        // 2. 当新旧物理记录均已存在且 oldId < targetId 时，先按 ID 升序锁住 oldPhysical，消除交叉编辑 (A<->B) 的 AB-BA 死锁环
        if (expectedTargetPhysicalId != null && oldPhysical.getId() < expectedTargetPhysicalId) {
            physicalFileMapper.selectByIdForUpdate(oldPhysical.getId());
        }

        // 3. 获取并锁定目标 physical_files 行（与物理删除路径在同一把行锁上串行化）
        LocalDateTime now = LocalDateTime.now();
        PhysicalFileEntity targetPhysical = physicalFileMapper.selectBySha256ForUpdate(newSha256);
        if (targetPhysical == null) {
            if (!hasFreshBlob) {
                throw new PhysicalObjectEvictedException(newSha256);
            }
            PhysicalFileEntity toInsert = new PhysicalFileEntity();
            toInsert.setSha256(newSha256);
            toInsert.setSize(newSize);
            toInsert.setStorageKey(storageKey);
            toInsert.setCreatedAt(now);
            try {
                physicalFileMapper.insert(toInsert);
                targetPhysical = toInsert;
            } catch (DuplicateKeyException dup) {
                targetPhysical = physicalFileMapper.selectBySha256ForUpdate(newSha256);
                if (targetPhysical == null) {
                    throw new PhysicalObjectEvictedException(newSha256);
                }
            }
        }

        // 3. 按新旧体积差值原子调整用户配额
        long quotaDelta = targetPhysical.getSize() - oldPhysical.getSize();
        if (quotaDelta > 0) {
            int updated = userMapper.incrementQuotaIfEnough(userId, quotaDelta);
            if (updated == 0) {
                throw new BizException(ErrorCode.QUOTA_EXCEEDED, "剩余存储空间不足");
            }
        } else if (quotaDelta < 0) {
            userMapper.decrementQuotaSafely(userId, -quotaDelta);
        }

        // 4. 基于旧 physical_file_id 的原子 CAS 条件更新逻辑文件指针
        int casUpdated = fileMapper.compareAndSwapPhysicalFile(
                lockedFile.getId(), userId, oldPhysical.getId(), targetPhysical.getId(), now);
        if (casUpdated == 0) {
            throw new BizException(ErrorCode.PRECONDITION_FAILED, "文件已被其他操作修改，请刷新后重试");
        }

        // 5. 若请求要求保存版本或执行回滚，则追加历史版本记录（普通编辑若最新快照已指向同一物理块则幂等跳过）
        if (createVersion && shouldAppendVersionRecord(lockedFile.getId(), targetPhysical.getId(), versionSource)) {
            FileVersionEntity version = new FileVersionEntity();
            version.setFileId(lockedFile.getId());
            version.setPhysicalFileId(targetPhysical.getId());
            version.setSource(versionSource);
            version.setRestoredFromVersionId(restoredFromVersionId);
            version.setCreatedAt(now);
            fileVersionMapper.insert(version);
        }

        // 6. 若物理对象发生变更，锁定旧物理行并执行当前读引用核查，归零则同事务回收并写 Outbox
        if (!oldPhysical.getId().equals(targetPhysical.getId())) {
            cleanupPhysicalIfUnreferenced(oldPhysical.getId(), "content_update_unreferenced:" + fileId);
        }

        UpdateContentResult res = new UpdateContentResult(
                lockedFile.getId(), lockedFile.getName(), targetPhysical.getSize(), targetPhysical.getSha256(), now);
        return new CommitOutcome(res, targetPhysical.getStorageKey());
    }

    private boolean shouldAppendVersionRecord(long fileId, long targetPhysicalId, String versionSource) {
        if (!"edit".equals(versionSource)) {
            return true;
        }
        FileVersionEntity latest = fileVersionMapper.selectOne(new LambdaQueryWrapper<FileVersionEntity>()
                .eq(FileVersionEntity::getFileId, fileId)
                .orderByDesc(FileVersionEntity::getId)
                .last("LIMIT 1"));
        return latest == null || !latest.getPhysicalFileId().equals(targetPhysicalId);
    }

    private void cleanupPhysicalIfUnreferenced(long physicalId, String reason) {
        PhysicalFileEntity lockedCandidate = physicalFileMapper.selectByIdForUpdate(physicalId);
        if (lockedCandidate == null) {
            return;
        }
        Long anyFileRef = fileMapper.findAnyIdByPhysicalFileIdForUpdate(physicalId);
        Long anyVersionRef = fileVersionMapper.findAnyIdByPhysicalFileIdForUpdate(physicalId);
        if (anyFileRef == null && anyVersionRef == null) {
            physicalFileMapper.deleteById(physicalId);
            outboxEventWriter.enqueueStorageDelete(lockedCandidate.getStorageKey(), reason);
        }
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

    private FileVersionEntity requireFileVersion(long fileId, long versionId) {
        FileVersionEntity version = fileVersionMapper.selectOne(new LambdaQueryWrapper<FileVersionEntity>()
                .eq(FileVersionEntity::getId, versionId)
                .eq(FileVersionEntity::getFileId, fileId));
        if (version == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "文件历史版本不存在");
        }
        return version;
    }

    private void validateUtf8(byte[] bytes) {
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
        } catch (CharacterCodingException e) {
            throw new BizException(ErrorCode.BAD_REQUEST, "正文必须是合法的 UTF-8 文本");
        }
    }

    private String computeSha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void compensateNewlyStoredObject(String newlyStoredKey) {
        if (newlyStoredKey == null) {
            return;
        }
        try {
            storageClient.delete(newlyStoredKey);
        } catch (Exception ex) {
            log.warn("Compensating delete failed for key={}, falling back to outbox: {}",
                    newlyStoredKey, ex.getMessage());
            outboxEventWriter.enqueueStorageDelete(newlyStoredKey, "content_update_tx_compensation");
        }
    }
}
