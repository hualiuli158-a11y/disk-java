package com.disk.core.service;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.mapper.CatalogQueryMapper;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 全局搜索服务：按名称模糊搜索当前用户的活跃文件和非根目录，
 * 支持类型筛选（all / folder / file）、排序（name / size / created_at / updated_at）与数据库层分页。
 */
@Service
@RequiredArgsConstructor
public class SearchService {

    public static final int DEFAULT_PAGE_SIZE = 50;
    public static final int MAX_PAGE_SIZE = 100;
    public static final int MAX_QUERY_LENGTH = 128;
    public static final long MAX_PAGINATION_OFFSET = 10_000L;

    private final CatalogQueryMapper catalogQueryMapper;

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
        if (query.length() > MAX_QUERY_LENGTH) {
            throw new BizException(ErrorCode.BAD_REQUEST, "搜索关键字长度不能超过 " + MAX_QUERY_LENGTH + " 个字符");
        }
        if (page < 1) {
            throw new BizException(ErrorCode.BAD_REQUEST, "页码必须大于等于 1");
        }
        if (pageSize < 1) {
            throw new BizException(ErrorCode.BAD_REQUEST, "每页数量必须大于等于 1");
        }
        int normalizedPageSize = Math.min(pageSize, MAX_PAGE_SIZE);
        if ((long) (page - 1) * normalizedPageSize > MAX_PAGINATION_OFFSET) {
            throw new BizException(ErrorCode.BAD_REQUEST, "搜索翻页深度超出上限，请缩小搜索关键字范围");
        }

        String type = normalizeType(rawType);
        String sort = normalizeSort(rawSort);
        String order = normalizeOrder(rawOrder);
        String likePattern = toSafeLikeContainsPattern(query);

        long folderTotal = ("all".equals(type) || "folder".equals(type))
                ? catalogQueryMapper.countSearchFolders(userId, likePattern)
                : 0L;
        long fileTotal = ("all".equals(type) || "file".equals(type))
                ? catalogQueryMapper.countSearchFiles(userId, likePattern)
                : 0L;

        long total = folderTotal + fileTotal;
        long totalPages = total == 0 ? 0 : (total + normalizedPageSize - 1) / normalizedPageSize;
        long offset = (long) (page - 1) * normalizedPageSize;

        if (total == 0 || offset >= total) {
            return new SearchResult(List.of(), page, normalizedPageSize, total, totalPages, query, type, sort, order);
        }

        List<CatalogQueryMapper.CatalogRow> rows = catalogQueryMapper.selectSearchPage(
                userId, likePattern, type, sort, order, normalizedPageSize, offset
        );
        List<SearchItem> pageItems = rows.stream()
                .map(r -> new SearchItem(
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

        return new SearchResult(pageItems, page, normalizedPageSize, total, totalPages, query, type, sort, order);
    }

    /**
     * 将用户输入安全转义为 SQL LIKE '%...%' 模式（配合 ESCAPE '/' 使用），
     * 防止 '%' 或 '_' 通配符注入导致全表匹配。
     */
    public static String toSafeLikeContainsPattern(String keyword) {
        String escaped = keyword
                .replace("/", "//")
                .replace("%", "/%")
                .replace("_", "/_");
        return "%" + escaped + "%";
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
}
