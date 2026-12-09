package com.disk.core.controller;

import com.disk.common.auth.UserContext;
import com.disk.core.entity.FolderEntity;
import com.disk.core.entity.TrashEntryEntity;
import com.disk.core.service.FolderService;
import com.disk.core.service.TrashService;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@Tag(name = "2. 目录管理", description = "根目录浏览、创建目录、查看目录内容、重命名、移动及软删除")
@RestController
@RequestMapping("/api/folders")
@RequiredArgsConstructor
public class FolderController {

    private final FolderService folderService;
    private final TrashService trashService;

    public record CreateFolderRequest(
            @NotNull @JsonProperty("parent_id") @JsonAlias("parentId") Long parentId,
            @NotBlank String name
    ) {}
    public record RenameFolderRequest(@NotBlank String name) {}
    public record MoveFolderRequest(
            @NotNull @JsonProperty("parent_id") @JsonAlias({"targetParentId", "target_parent_id"}) Long targetParentId
    ) {}

    @Operation(summary = "批量解析指定目录列表的展示路径")
    @GetMapping("/paths")
    public Map<String, Map<String, String>> resolveFolderPaths(
            @RequestParam(value = "ids", required = false) List<Long> ids) {
        return Map.of("paths", folderService.resolveFolderPaths(UserContext.requireUserId(), ids));
    }

    @Operation(summary = "查询根目录及一级子目录")
    @GetMapping("/root/children")
    public Map<String, Object> listRootChildren() {
        long userId = UserContext.requireUserId();
        FolderEntity root = folderService.getRootFolder(userId);
        List<FolderEntity> children = folderService.listChildren(userId, root.getId());
        return Map.of("root", root, "children", children);
    }

    @Operation(summary = "创建子目录")
    @PostMapping
    public FolderEntity createFolder(@Valid @RequestBody CreateFolderRequest req) {
        return folderService.createChildFolder(UserContext.requireUserId(), req.parentId(), req.name());
    }

    @Operation(summary = "查询指定目录的子目录列表")
    @GetMapping("/{id}/children")
    public Map<String, Object> listChildren(@PathVariable("id") long folderId) {
        long userId = UserContext.requireUserId();
        FolderEntity folder = folderService.requireActiveFolder(userId, folderId);
        List<FolderEntity> children = folderService.listChildren(userId, folderId);
        return Map.of("folder", folder, "children", children);
    }

    @Operation(summary = "查询指定目录的完整内容（子目录 + 文件，支持分页排序）")
    @GetMapping("/{id}/contents")
    public FolderService.FolderContentsPage listContents(
            @PathVariable("id") long folderId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "page_size", defaultValue = "100") int pageSize,
            @RequestParam(value = "sort", defaultValue = "name") String sort,
            @RequestParam(value = "order", defaultValue = "asc") String order) {
        return folderService.listContentsPage(UserContext.requireUserId(), folderId, page, pageSize, sort, order);
    }

    @Operation(summary = "查询指定目录中的直接文件列表")
    @GetMapping("/{id}/files")
    public FolderService.FolderFilesResult listFiles(@PathVariable("id") long folderId) {
        return folderService.listFiles(UserContext.requireUserId(), folderId);
    }

    @Operation(summary = "重命名目录")
    @PatchMapping("/{id}")
    public FolderEntity renameFolder(@PathVariable("id") long folderId,
                                     @Valid @RequestBody RenameFolderRequest req) {
        return folderService.renameFolder(UserContext.requireUserId(), folderId, req.name());
    }

    @Operation(summary = "移动目录到目标父目录")
    @PatchMapping("/{id}/move")
    public FolderEntity moveFolder(@PathVariable("id") long folderId,
                                   @Valid @RequestBody MoveFolderRequest req) {
        return folderService.moveFolder(UserContext.requireUserId(), folderId, req.targetParentId());
    }

    @Operation(summary = "软删除目录（含子树）至回收站")
    @DeleteMapping("/{id}")
    public TrashEntryEntity deleteFolder(@PathVariable("id") long folderId) {
        return trashService.softDeleteFolder(UserContext.requireUserId(), folderId);
    }
}
