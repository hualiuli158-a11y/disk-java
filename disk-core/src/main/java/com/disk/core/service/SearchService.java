package com.disk.core.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.entity.FileEntity;
import com.disk.core.entity.FolderEntity;
import com.disk.core.entity.PhysicalFileEntity;
import com.disk.core.mapper.FileMapper;
import com.disk.core.mapper.FolderMapper;
import com.disk.core.mapper.PhysicalFileMapper;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 全局搜索服务：按名称模糊搜索当前用户的活跃文件和非根目录，
 * 支持类型筛选（all / folder / file）、排序（name / size / created_at / updated_at）与分页。
 */
@Service
@RequiredArgsConstructor
public class SearchService {

    public static final int DEFAULT_PAGE_SIZE = 50;
    public static final int MAX_PAGE_SIZE = 100;

    private final FolderMapper folderMapper;
    private final FileMapper fileMapper;
    private final PhysicalFileMapper physicalFileMapper;

    public record SearchItem(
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

    public record SearchResult(
            List<SearchItem> items,
            int page,
            @JsonProperty("page_size")
            int pageSize,
            long total,
            @JsonProperty("total_pages")
            long totalPages,
            String query,
            String type,
            String sort,
            String order
    ) {}

    public SearchResult search(long userId, String rawQuery, String rawType,
                               int page, int pageSize, String rawSort, String rawOrder) {
        if (rawQuery == null || rawQuery.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "搜索关键字不能为空");
        }
        String query = rawQuery.trim();
        if (page < 1) {
            throw new BizException(ErrorCode.BAD_REQUEST, "页码必须大于等于 1");
        }
        if (pageSize < 1) {
            throw new BizException(ErrorCode.BAD_REQUEST, "每页数量必须大于等于 1");
        }
        int normalizedPageSize = Math.min(pageSize, MAX_PAGE_SIZE);

        String type = normalizeType(rawType);
        String sort = normalizeSort(rawSort);
        String order = normalizeOrder(rawOrder);

        List<SearchItem> matched = new ArrayList<>();

        if ("all".equals(type) || "folder".equals(type)) {
            List<FolderEntity> folders = folderMapper.selectList(
                    new LambdaQueryWrapper<FolderEntity>()
                            .eq(FolderEntity::getUserId, userId)
                            .isNotNull(FolderEntity::getParentId)
                            .eq(FolderEntity::getDeletionKey, "")
                            .like(FolderEntity::getName, query)
            );
            for (FolderEntity folder : folders) {
                matched.add(new SearchItem(
                        folder.getId(),
                        "folder",
                        folder.getParentId(),
                        folder.getName(),
                        null,
                        null,
                        folder.getCreatedAt(),
                        folder.getUpdatedAt()
                ));
            }
        }

        if ("all".equals(type) || "file".equals(type)) {
            List<FileEntity> files = fileMapper.selectList(
                    new LambdaQueryWrapper<FileEntity>()
                            .eq(FileEntity::getUserId, userId)
                            .eq(FileEntity::getDeletionKey, "")
                            .like(FileEntity::getName, query)
            );
            if (!files.isEmpty()) {
                Set<Long> physicalIds = files.stream()
                        .map(FileEntity::getPhysicalFileId)
                        .collect(Collectors.toSet());
                Map<Long, PhysicalFileEntity> physicalMap = physicalFileMapper.selectBatchIds(physicalIds).stream()
                        .collect(Collectors.toMap(PhysicalFileEntity::getId, Function.identity()));

                for (FileEntity file : files) {
                    PhysicalFileEntity physical = physicalMap.get(file.getPhysicalFileId());
                    matched.add(new SearchItem(
                            file.getId(),
                            "file",
                            file.getFolderId(),
                            file.getName(),
                            physical != null ? physical.getSize() : 0L,
                            physical != null ? physical.getSha256() : "",
                            file.getCreatedAt(),
                            file.getUpdatedAt()
                    ));
                }
            }
        }

        matched.sort(buildComparator(sort, order));

        long total = matched.size();
        long totalPages = total == 0 ? 0 : (total + normalizedPageSize - 1) / normalizedPageSize;
        int fromIndex = (page - 1) * normalizedPageSize;
        List<SearchItem> pageItems;
        if (fromIndex >= matched.size()) {
            pageItems = List.of();
        } else {
            int toIndex = Math.min(fromIndex + normalizedPageSize, matched.size());
            pageItems = matched.subList(fromIndex, toIndex);
        }

        return new SearchResult(pageItems, page, normalizedPageSize, total, totalPages, query, type, sort, order);
    }

    private String normalizeType(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return "all";
        }
        String t = rawType.trim().toLowerCase();
        if (!t.equals("all") && !t.equals("folder") && !t.equals("file")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不支持的搜索类型: " + rawType);
        }
        return t;
    }

    private String normalizeSort(String rawSort) {
        if (rawSort == null || rawSort.isBlank()) {
            return "updated_at";
        }
        String s = rawSort.trim().toLowerCase();
        if (!s.equals("name") && !s.equals("size") && !s.equals("created_at") && !s.equals("updated_at")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不支持的排序字段: " + rawSort);
        }
        return s;
    }

    private String normalizeOrder(String rawOrder) {
        if (rawOrder == null || rawOrder.isBlank()) {
            return "desc";
        }
        String o = rawOrder.trim().toLowerCase();
        if (!o.equals("asc") && !o.equals("desc")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不支持的排序方向: " + rawOrder);
        }
        return o;
    }

    private Comparator<SearchItem> buildComparator(String sort, String order) {
        Comparator<SearchItem> primary = switch (sort) {
            case "name" -> Comparator.comparing(SearchItem::name, String.CASE_INSENSITIVE_ORDER);
            case "size" -> Comparator.comparingLong(item -> item.size() != null ? item.size() : -1L);
            case "created_at" -> Comparator.comparing(SearchItem::createdAt,
                    Comparator.nullsFirst(Comparator.naturalOrder()));
            default -> Comparator.comparing(SearchItem::updatedAt,
                    Comparator.nullsFirst(Comparator.naturalOrder()));
        };
        if ("desc".equals(order)) {
            primary = primary.reversed();
        }
        return primary.thenComparingLong(SearchItem::id);
    }
}
