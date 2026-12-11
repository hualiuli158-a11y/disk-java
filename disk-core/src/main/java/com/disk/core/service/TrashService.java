package com.disk.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.disk.common.concurrency.RedisQuotaGuard;
import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.cache.FileMetadataCache;
import com.disk.core.entity.FileEntity;
import com.disk.core.entity.FileVersionEntity;
import com.disk.core.entity.FolderEntity;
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
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;

/**
 * 回收站服务：
 * - 软删除（文件 / 文件夹子树）
 * - 恢复（原父目录失效时自动回退至用户根目录，同名冲突返回 409）
 * - 永久删除（同事务内硬删逻辑记录、返还配额、引用计数归零时写入 Outbox 本地消息表，异步清理 C++ 物理对象）
 */
@Service
@RequiredArgsConstructor
public class TrashService {

    public static final String RESOURCE_FILE = "file";
    public static final String RESOURCE_FOLDER = "folder";
    private static final int TRASH_RETENTION_DAYS = 30;

    private final TrashEntryMapper trashEntryMapper;
    private final FileMapper fileMapper;
    private final FolderMapper folderMapper;
    private final FileVersionMapper fileVersionMapper;
    private final PhysicalFileMapper physicalFileMapper;
    private final UserMapper userMapper;
    private final FolderService folderService;
    private final FileMetadataCache metadataCache;
    private final RedisQuotaGuard quotaGuard;
    private final OutboxEventWriter outboxEventWriter;
    private final DeadlockRetryExecutor deadlockRetryExecutor;

    public List<TrashEntryEntity> listTrash(long userId) {
        return trashEntryMapper.selectList(new LambdaQueryWrapper<TrashEntryEntity>()
                .eq(TrashEntryEntity::getUserId, userId)
                .orderByDesc(TrashEntryEntity::getTrashedAt));
    }

    @Transactional(rollbackFor = Exception.class)
    public TrashEntryEntity softDeleteFile(long userId, long fileId) {
        FileEntity file = fileMapper.selectOne(new LambdaQueryWrapper<FileEntity>()
                .eq(FileEntity::getId, fileId)
                .eq(FileEntity::getUserId, userId)
                .eq(FileEntity::getDeletionKey, ""));
        if (file == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "文件不存在或已在回收站");
        }

        LocalDateTime now = LocalDateTime.now();
        TrashEntryEntity entry = createTrashEntry(userId, RESOURCE_FILE, fileId, file.getFolderId(), file.getName(), now);
        String deletionKey = "trash:" + entry.getId();

        file.setTrashId(entry.getId());
        file.setDeletionKey(deletionKey);
        file.setDeletedAt(now);
        file.setUpdatedAt(now);
        fileMapper.updateById(file);
        metadataCache.evictAfterCommit(fileId);
        return entry;
    }

    @Transactional(rollbackFor = Exception.class)
    public TrashEntryEntity softDeleteFolder(long userId, long folderId) {
        FolderEntity rootTarget = folderService.requireActiveFolder(userId, folderId);
        if (rootTarget.getParentId() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不允许删除根目录");
        }

        LocalDateTime now = LocalDateTime.now();
        TrashEntryEntity entry = createTrashEntry(
                userId, RESOURCE_FOLDER, folderId, rootTarget.getParentId(), rootTarget.getName(), now);
        String deletionKey = "trash:" + entry.getId();

        // BFS 收集整棵活跃子树
        List<FolderEntity> subtreeFolders = collectActiveSubtreeFolders(userId, rootTarget);
        for (FolderEntity folder : subtreeFolders) {
            folder.setTrashId(entry.getId());
            folder.setDeletionKey(deletionKey);
            folder.setDeletedAt(now);
            folder.setUpdatedAt(now);
            folderMapper.updateById(folder);

            List<FileEntity> filesInFolder = fileMapper.selectList(new LambdaQueryWrapper<FileEntity>()
                    .eq(FileEntity::getUserId, userId)
                    .eq(FileEntity::getFolderId, folder.getId())
                    .eq(FileEntity::getDeletionKey, ""));
            for (FileEntity file : filesInFolder) {
                file.setTrashId(entry.getId());
                file.setDeletionKey(deletionKey);
                file.setDeletedAt(now);
                file.setUpdatedAt(now);
                fileMapper.updateById(file);
                metadataCache.evictAfterCommit(file.getId());
            }
        }
        return entry;
    }

    @Transactional(rollbackFor = Exception.class)
    public void restore(long userId, long trashId) {
        TrashEntryEntity entry = requireTrashEntry(userId, trashId);
        long targetParentId = resolveRestoreParentId(userId, entry.getOriginalParentId());
        LocalDateTime now = LocalDateTime.now();

        if (RESOURCE_FILE.equals(entry.getResourceType())) {
            FileEntity file = fileMapper.selectOne(new LambdaQueryWrapper<FileEntity>()
                    .eq(FileEntity::getId, entry.getResourceId())
                    .eq(FileEntity::getUserId, userId)
                    .eq(FileEntity::getTrashId, trashId));
            if (file == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "待恢复的文件记录不存在");
            }
            assertNoActiveFileConflict(userId, targetParentId, file.getName());
            file.setFolderId(targetParentId);
            file.setDeletionKey("");
            file.setTrashId(null);
            file.setDeletedAt(null);
            file.setUpdatedAt(now);
            fileMapper.updateById(file);
            metadataCache.evictAfterCommit(file.getId());
        } else if (RESOURCE_FOLDER.equals(entry.getResourceType())) {
            FolderEntity topFolder = folderMapper.selectOne(new LambdaQueryWrapper<FolderEntity>()
                    .eq(FolderEntity::getId, entry.getResourceId())
                    .eq(FolderEntity::getUserId, userId)
                    .eq(FolderEntity::getTrashId, trashId));
            if (topFolder == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "待恢复的目录记录不存在");
            }
            assertNoActiveFolderConflict(userId, targetParentId, topFolder.getName());

            List<FolderEntity> trashedFolders = folderMapper.selectList(new LambdaQueryWrapper<FolderEntity>()
                    .eq(FolderEntity::getUserId, userId)
                    .eq(FolderEntity::getTrashId, trashId));
            for (FolderEntity folder : trashedFolders) {
                if (folder.getId().equals(topFolder.getId())) {
                    folder.setParentId(targetParentId);
                }
                folder.setDeletionKey("");
                folder.setTrashId(null);
                folder.setDeletedAt(null);
                folder.setUpdatedAt(now);
                folderMapper.updateById(folder);
            }

            List<FileEntity> trashedFiles = fileMapper.selectList(new LambdaQueryWrapper<FileEntity>()
                    .eq(FileEntity::getUserId, userId)
                    .eq(FileEntity::getTrashId, trashId));
            for (FileEntity file : trashedFiles) {
                file.setDeletionKey("");
                file.setTrashId(null);
                file.setDeletedAt(null);
                file.setUpdatedAt(now);
                fileMapper.updateById(file);
                metadataCache.evictAfterCommit(file.getId());
            }
        }
        trashEntryMapper.deleteById(trashId);
    }

    /**
     * 永久删除回收站条目（外层包裹死锁自动重试，在每次重试中开启独立新短事务）：
     * 1. 硬删逻辑文件、历史版本、子目录与回收站条目
     * 2. 原子返还用户配额
     * 3. 按物理 ID 升序加排他锁核查引用；若引用归零则删 physical_files 并写入 Outbox 事件
     */
    public int permanentlyDelete(long userId, long trashId) {
        return deadlockRetryExecutor.execute(() -> doPermanentlyDeleteInTx(userId, trashId));
    }

    private int doPermanentlyDeleteInTx(long userId, long trashId) {
        TrashEntryEntity entry = requireTrashEntry(userId, trashId);

        List<FileEntity> filesToDelete = fileMapper.selectList(new LambdaQueryWrapper<FileEntity>()
                .eq(FileEntity::getUserId, userId)
                .eq(FileEntity::getTrashId, trashId));

        Set<Long> candidatePhysicalIds = new HashSet<>();
        long reclaimedQuota = 0L;

        for (FileEntity file : filesToDelete) {
            candidatePhysicalIds.add(file.getPhysicalFileId());
            PhysicalFileEntity currentPhysical = physicalFileMapper.selectById(file.getPhysicalFileId());
            if (currentPhysical != null) {
                reclaimedQuota += currentPhysical.getSize();
            }

            List<FileVersionEntity> versions = fileVersionMapper.selectList(new LambdaQueryWrapper<FileVersionEntity>()
                    .eq(FileVersionEntity::getFileId, file.getId()));
            for (FileVersionEntity v : versions) {
                candidatePhysicalIds.add(v.getPhysicalFileId());
            }
            fileVersionMapper.delete(new LambdaQueryWrapper<FileVersionEntity>()
                    .eq(FileVersionEntity::getFileId, file.getId()));
            fileMapper.deleteById(file.getId());
            metadataCache.evictAfterCommit(file.getId());
        }

        if (RESOURCE_FOLDER.equals(entry.getResourceType())) {
            List<FolderEntity> foldersToDelete = folderMapper.selectList(new LambdaQueryWrapper<FolderEntity>()
                    .eq(FolderEntity::getUserId, userId)
                    .eq(FolderEntity::getTrashId, trashId));
            // 按 ID 倒序（近似自底向上）删除，降低外键约束冲突风险
            foldersToDelete.sort((a, b) -> Long.compare(b.getId(), a.getId()));
            for (FolderEntity folder : foldersToDelete) {
                folderMapper.deleteById(folder.getId());
            }
        }

        trashEntryMapper.deleteById(trashId);

        if (reclaimedQuota > 0) {
            userMapper.decrementQuotaSafely(userId, reclaimedQuota);
            runAfterCommit(() -> quotaGuard.evict(userId));
        }

        int enqueuedCleanups = 0;
        // 按物理文件 ID 升序加锁，避免多事务并发永久删除时出现循环等待死锁
        List<Long> sortedPhysicalIds = candidatePhysicalIds.stream().sorted().toList();
        for (Long physicalId : sortedPhysicalIds) {
            PhysicalFileEntity lockedPhysical = physicalFileMapper.selectByIdForUpdate(physicalId);
            if (lockedPhysical == null) {
                continue;
            }
            Long anyFileRef = fileMapper.findAnyIdByPhysicalFileIdForUpdate(physicalId);
            Long anyVersionRef = fileVersionMapper.findAnyIdByPhysicalFileIdForUpdate(physicalId);

            if (anyFileRef == null && anyVersionRef == null) {
                physicalFileMapper.deleteById(physicalId);
                // 同事务内写入本地消息表，保证 DB 提交成功则物理清理事件必达
                outboxEventWriter.enqueueStorageDelete(lockedPhysical.getStorageKey(), "trash_permanent_delete:" + trashId);
                enqueuedCleanups++;
            }
        }
        return enqueuedCleanups;
    }

    private TrashEntryEntity createTrashEntry(long userId, String resourceType, long resourceId,
                                              Long originalParentId, String name, LocalDateTime now) {
        TrashEntryEntity entry = new TrashEntryEntity();
        entry.setUserId(userId);
        entry.setResourceType(resourceType);
        entry.setResourceId(resourceId);
        entry.setOriginalParentId(originalParentId);
        entry.setName(name);
        entry.setTrashedAt(now);
        entry.setExpiresAt(now.plusDays(TRASH_RETENTION_DAYS));
        trashEntryMapper.insert(entry);
        return entry;
    }

    private TrashEntryEntity requireTrashEntry(long userId, long trashId) {
        TrashEntryEntity entry = trashEntryMapper.selectOne(new LambdaQueryWrapper<TrashEntryEntity>()
                .eq(TrashEntryEntity::getId, trashId)
                .eq(TrashEntryEntity::getUserId, userId));
        if (entry == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "回收站条目不存在");
        }
        return entry;
    }

    private long resolveRestoreParentId(long userId, Long originalParentId) {
        if (originalParentId != null) {
            FolderEntity originalParent = folderMapper.selectOne(new LambdaQueryWrapper<FolderEntity>()
                    .eq(FolderEntity::getId, originalParentId)
                    .eq(FolderEntity::getUserId, userId)
                    .eq(FolderEntity::getDeletionKey, ""));
            if (originalParent != null) {
                return originalParent.getId();
            }
        }
        return folderService.getRootFolder(userId).getId();
    }

    private List<FolderEntity> collectActiveSubtreeFolders(long userId, FolderEntity rootTarget) {
        List<FolderEntity> result = new ArrayList<>();
        Queue<FolderEntity> queue = new ArrayDeque<>();
        queue.add(rootTarget);
        while (!queue.isEmpty()) {
            FolderEntity current = queue.poll();
            result.add(current);
            List<FolderEntity> children = folderMapper.selectList(new LambdaQueryWrapper<FolderEntity>()
                    .eq(FolderEntity::getUserId, userId)
                    .eq(FolderEntity::getParentId, current.getId())
                    .eq(FolderEntity::getDeletionKey, ""));
            if (children != null) {
                queue.addAll(children);
            }
        }
        Collections.reverse(result);
        return result;
    }

    private void assertNoActiveFileConflict(long userId, long folderId, String name) {
        Long count = fileMapper.selectCount(new LambdaQueryWrapper<FileEntity>()
                .eq(FileEntity::getUserId, userId)
                .eq(FileEntity::getFolderId, folderId)
                .eq(FileEntity::getName, name)
                .eq(FileEntity::getDeletionKey, ""));
        if (count != null && count > 0) {
            throw new BizException(ErrorCode.CONFLICT, "目标目录下已存在同名文件: " + name);
        }
    }

    private void assertNoActiveFolderConflict(long userId, long parentId, String name) {
        Long count = folderMapper.selectCount(new LambdaQueryWrapper<FolderEntity>()
                .eq(FolderEntity::getUserId, userId)
                .eq(FolderEntity::getParentId, parentId)
                .eq(FolderEntity::getName, name)
                .eq(FolderEntity::getDeletionKey, ""));
        if (count != null && count > 0) {
            throw new BizException(ErrorCode.CONFLICT, "目标目录下已存在同名文件夹: " + name);
        }
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
