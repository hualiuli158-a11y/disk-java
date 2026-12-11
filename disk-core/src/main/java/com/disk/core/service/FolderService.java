package com.disk.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.cache.RootFolderCache;
import com.disk.core.entity.FileEntity;
import com.disk.core.entity.FolderEntity;
import com.disk.core.entity.PhysicalFileEntity;
import com.disk.core.mapper.CatalogQueryMapper;
import com.disk.core.mapper.FileMapper;
import com.disk.core.mapper.FolderMapper;
import com.disk.core.mapper.PhysicalFileMapper;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class FolderService {

    private final FolderMapper folderMapper;
    private final FileMapper fileMapper;
    private final PhysicalFileMapper physicalFileMapper;
    private final CatalogQueryMapper catalogQueryMapper;
    private final RootFolderCache rootFolderCache;

    public record FolderContents(FolderEntity folder, List<FolderEntity> folders, List<FileEntity> files) {}

    public record ContentItem(
            long id,
            String type,
            @JsonProperty("parent_id")
            Long parentId,
            String name,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            Long size,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String sha256,
            @JsonProperty("created_at")
            LocalDateTime createdAt,
            @JsonProperty("updated_at")
            LocalDateTime updatedAt
    ) {}

    public record FolderContentsPage(
            List<ContentItem> items,
            int page,
            @JsonProperty("page_size")
            int pageSize,
            long total,
            @JsonProperty("total_pages")
            long totalPages
    ) {}

    public record FolderFileItem(
            long id,
            @JsonProperty("folder_id")
            long folderId,
            String name,
            long size,
            String sha256,
            @JsonProperty("created_at")
            LocalDateTime createdAt
    ) {}

    public record FolderFilesResult(
            @JsonProperty("folder_id")
            long folderId,
            List<FolderFileItem> files
    ) {}

    public FolderEntity getRootFolder(long userId) {
        return rootFolderCache.getOrLoad(userId, () -> Optional.ofNullable(
                folderMapper.selectOne(new LambdaQueryWrapper<FolderEntity>()
                        .eq(FolderEntity::getUserId, userId)
                        .isNull(FolderEntity::getParentId)
                        .eq(FolderEntity::getDeletionKey, ""))
        )).orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "用户根目录不存在"));
    }

    public FolderEntity requireActiveFolder(long userId, long folderId) {
        FolderEntity folder = folderMapper.selectOne(new LambdaQueryWrapper<FolderEntity>()
                .eq(FolderEntity::getId, folderId)
                .eq(FolderEntity::getUserId, userId)
                .eq(FolderEntity::getDeletionKey, ""));
        if (folder == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "目录不存在或无权限访问");
        }
        return folder;
    }

    public List<FolderEntity> listChildren(long userId, long parentId) {
        requireActiveFolder(userId, parentId);
        return folderMapper.selectList(new LambdaQueryWrapper<FolderEntity>()
                .eq(FolderEntity::getUserId, userId)
                .eq(FolderEntity::getParentId, parentId)
                .eq(FolderEntity::getDeletionKey, "")
                .orderByAsc(FolderEntity::getName));
    }

    public FolderContents listContents(long userId, long folderId) {
        FolderEntity folder = requireActiveFolder(userId, folderId);
        List<FolderEntity> childFolders = folderMapper.selectList(new LambdaQueryWrapper<FolderEntity>()
                .eq(FolderEntity::getUserId, userId)
                .eq(FolderEntity::getParentId, folderId)
                .eq(FolderEntity::getDeletionKey, "")
                .orderByAsc(FolderEntity::getName));
        List<FileEntity> childFiles = fileMapper.selectList(new LambdaQueryWrapper<FileEntity>()
                .eq(FileEntity::getUserId, userId)
                .eq(FileEntity::getFolderId, folderId)
                .eq(FileEntity::getDeletionKey, "")
                .orderByAsc(FileEntity::getName));
        return new FolderContents(folder, childFolders, childFiles);
    }

    public static final long MAX_PAGINATION_OFFSET = 10_000L;

    public FolderContentsPage listContentsPage(long userId, long folderId, int page, int pageSize,
                                               String rawSort, String rawOrder) {
        requireActiveFolder(userId, folderId);
        int safePage = Math.max(1, page);
        int safePageSize = Math.min(Math.max(1, pageSize), 100);
        long requestedOffset = (long) (safePage - 1) * safePageSize;
        if (requestedOffset > MAX_PAGINATION_OFFSET) {
            throw new BizException(ErrorCode.BAD_REQUEST, "分页深度超出上限，请通过搜索或子目录缩小范围");
        }
        String sort = normalizeSort(rawSort);
        String order = "desc".equalsIgnoreCase(rawOrder == null ? "" : rawOrder.trim()) ? "desc" : "asc";

        Long folderCount = folderMapper.selectCount(new LambdaQueryWrapper<FolderEntity>()
                .eq(FolderEntity::getUserId, userId)
                .eq(FolderEntity::getParentId, folderId)
                .eq(FolderEntity::getDeletionKey, ""));
        Long fileCount = fileMapper.selectCount(new LambdaQueryWrapper<FileEntity>()
                .eq(FileEntity::getUserId, userId)
                .eq(FileEntity::getFolderId, folderId)
                .eq(FileEntity::getDeletionKey, ""));

        long total = (folderCount != null ? folderCount : 0L) + (fileCount != null ? fileCount : 0L);
        long totalPages = total == 0 ? 0 : (total + safePageSize - 1) / safePageSize;
        long offset = (long) (safePage - 1) * safePageSize;
        if (total == 0 || offset >= total) {
            return new FolderContentsPage(List.of(), safePage, safePageSize, total, totalPages);
        }

        List<CatalogQueryMapper.CatalogRow> rows = catalogQueryMapper.selectFolderContentsPage(
                userId, folderId, sort, order, safePageSize, offset
        );
        List<ContentItem> pageItems = rows.stream()
                .map(r -> new ContentItem(
                        r.getId(),
                        r.getType(),
                        r.getParentId(),
                        r.getName(),
                        r.getSize(),
                        r.getSha256(),
                        r.getCreatedAt(),
                        r.getUpdatedAt()
                ))
                .toList();
        return new FolderContentsPage(pageItems, safePage, safePageSize, total, totalPages);
    }

    private String normalizeSort(String rawSort) {
        if (rawSort == null || rawSort.isBlank()) {
            return "name";
        }
        String s = rawSort.trim().toLowerCase();
        return switch (s) {
            case "size", "created_at", "updated_at" -> s;
            default -> "name";
        };
    }

    public FolderFilesResult listFiles(long userId, long folderId) {
        requireActiveFolder(userId, folderId);
        List<FileEntity> files = fileMapper.selectList(new LambdaQueryWrapper<FileEntity>()
                .eq(FileEntity::getUserId, userId)
                .eq(FileEntity::getFolderId, folderId)
                .eq(FileEntity::getDeletionKey, "")
                .orderByAsc(FileEntity::getName));
        if (files.isEmpty()) {
            return new FolderFilesResult(folderId, List.of());
        }

        Set<Long> physicalIds = files.stream()
                .map(FileEntity::getPhysicalFileId)
                .collect(Collectors.toSet());
        Map<Long, PhysicalFileEntity> physicalMap = physicalFileMapper.selectBatchIds(physicalIds).stream()
                .collect(Collectors.toMap(PhysicalFileEntity::getId, Function.identity()));

        List<FolderFileItem> items = new ArrayList<>(files.size());
        for (FileEntity file : files) {
            PhysicalFileEntity physical = physicalMap.get(file.getPhysicalFileId());
            items.add(new FolderFileItem(
                    file.getId(),
                    file.getFolderId(),
                    file.getName(),
                    physical != null ? physical.getSize() : 0L,
                    physical != null ? physical.getSha256() : "",
                    file.getCreatedAt()
            ));
        }
        return new FolderFilesResult(folderId, items);
    }

    /**
     * 批量解析目录面包屑展示路径（如 "我的空间 / 项目资料 / 2026"），
     * 按层级前沿批量 IN 查询父链，供前端搜索结果页一次请求完成路径渲染，消除递归 N+1 请求。
     */
    public Map<String, String> resolveFolderPaths(long userId, List<Long> folderIds) {
        if (folderIds == null || folderIds.isEmpty()) {
            return Map.of();
        }
        Set<Long> targets = folderIds.stream()
                .filter(id -> id != null && id > 0)
                .limit(100)
                .collect(Collectors.toSet());
        if (targets.isEmpty()) {
            return Map.of();
        }

        Map<Long, FolderEntity> loaded = new java.util.HashMap<>();
        Set<Long> frontier = new java.util.HashSet<>(targets);
        int depthGuard = 0;
        while (!frontier.isEmpty() && depthGuard++ < 64) {
            List<FolderEntity> batch = folderMapper.selectList(new LambdaQueryWrapper<FolderEntity>()
                    .eq(FolderEntity::getUserId, userId)
                    .eq(FolderEntity::getDeletionKey, "")
                    .in(FolderEntity::getId, frontier));
            frontier.clear();
            for (FolderEntity folder : batch) {
                loaded.put(folder.getId(), folder);
            }
            for (FolderEntity folder : batch) {
                Long parentId = folder.getParentId();
                if (parentId != null && !loaded.containsKey(parentId)) {
                    frontier.add(parentId);
                }
            }
        }

        Map<String, String> paths = new java.util.LinkedHashMap<>();
        for (Long targetId : targets) {
            List<String> segments = new ArrayList<>();
            Set<Long> visited = new java.util.HashSet<>();
            Long cursor = targetId;
            boolean reachedRoot = false;
            while (cursor != null && visited.add(cursor)) {
                FolderEntity current = loaded.get(cursor);
                if (current == null) {
                    break;
                }
                if (current.getParentId() == null) {
                    reachedRoot = true;
                    break;
                }
                segments.add(current.getName());
                cursor = current.getParentId();
            }
            if (reachedRoot) {
                java.util.Collections.reverse(segments);
                List<String> full = new ArrayList<>(segments.size() + 1);
                full.add("我的空间");
                full.addAll(segments);
                paths.put(String.valueOf(targetId), String.join(" / ", full));
            }
        }
        return paths;
    }

    @Transactional(rollbackFor = Exception.class)
    public FolderEntity createChildFolder(long userId, long parentId, String rawName) {
        String name = normalizeName(rawName);
        requireActiveFolder(userId, parentId);
        assertNoSiblingConflict(userId, parentId, name, null);

        LocalDateTime now = LocalDateTime.now();
        FolderEntity folder = new FolderEntity();
        folder.setUserId(userId);
        folder.setParentId(parentId);
        folder.setName(name);
        folder.setDeletionKey("");
        folder.setCreatedAt(now);
        folder.setUpdatedAt(now);
        folderMapper.insert(folder);
        return folder;
    }

    @Transactional(rollbackFor = Exception.class)
    public FolderEntity renameFolder(long userId, long folderId, String rawNewName) {
        String newName = normalizeName(rawNewName);
        FolderEntity folder = requireActiveFolder(userId, folderId);
        if (folder.getParentId() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不允许重命名根目录");
        }
        assertNoSiblingConflict(userId, folder.getParentId(), newName, folderId);

        folder.setName(newName);
        folder.setUpdatedAt(LocalDateTime.now());
        folderMapper.updateById(folder);
        return folder;
    }

    @Transactional(rollbackFor = Exception.class)
    public FolderEntity moveFolder(long userId, long folderId, long targetParentId) {
        FolderEntity folder = requireActiveFolder(userId, folderId);
        if (folder.getParentId() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不允许移动根目录");
        }
        if (folderId == targetParentId) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不能将目录移动到自身");
        }
        FolderEntity targetParent = requireActiveFolder(userId, targetParentId);

        // 向上回溯目标目录的父链，防止将目录移动到自己的子树下形成环
        Long cursorParentId = targetParent.getParentId();
        int guard = 0;
        while (cursorParentId != null) {
            if (cursorParentId == folderId) {
                throw new BizException(ErrorCode.BAD_REQUEST, "不能将目录移动到其子目录下");
            }
            if (++guard > 256) {
                throw new BizException(ErrorCode.INTERNAL_ERROR, "目录层级超过最大深度限制");
            }
            FolderEntity ancestor = folderMapper.selectById(cursorParentId);
            cursorParentId = (ancestor != null) ? ancestor.getParentId() : null;
        }

        if (!Objects.equals(folder.getParentId(), targetParentId)) {
            assertNoSiblingConflict(userId, targetParentId, folder.getName(), folderId);
            folder.setParentId(targetParentId);
            folder.setUpdatedAt(LocalDateTime.now());
            folderMapper.updateById(folder);
        }
        return folder;
    }

    private void assertNoSiblingConflict(long userId, long parentId, String name, Long excludeId) {
        LambdaQueryWrapper<FolderEntity> wrapper = new LambdaQueryWrapper<FolderEntity>()
                .eq(FolderEntity::getUserId, userId)
                .eq(FolderEntity::getParentId, parentId)
                .eq(FolderEntity::getName, name)
                .eq(FolderEntity::getDeletionKey, "");
        if (excludeId != null) {
            wrapper.ne(FolderEntity::getId, excludeId);
        }
        Long count = folderMapper.selectCount(wrapper);
        if (count != null && count > 0) {
            throw new BizException(ErrorCode.CONFLICT, "目标目录下已存在同名文件夹: " + name);
        }
    }

    private String normalizeName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "名称不能为空");
        }
        String trimmed = rawName.trim();
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.equals(".") || trimmed.equals("..")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "目录名包含非法字符");
        }
        return trimmed;
    }
}
