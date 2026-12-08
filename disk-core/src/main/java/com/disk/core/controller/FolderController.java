package com.disk.core.controller;

import com.disk.common.auth.UserContext;
import com.disk.core.entity.FolderEntity;
import com.disk.core.entity.TrashEntryEntity;
import com.disk.core.service.FolderService;
import com.disk.core.service.TrashService;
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
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/folders")
@RequiredArgsConstructor
public class FolderController {

    private final FolderService folderService;
    private final TrashService trashService;

    public record CreateFolderRequest(@NotNull Long parentId, @NotBlank String name) {}
    public record RenameFolderRequest(@NotBlank String name) {}
    public record MoveFolderRequest(@NotNull Long targetParentId) {}

    @GetMapping("/root/children")
    public Map<String, Object> listRootChildren() {
        long userId = UserContext.requireUserId();
        FolderEntity root = folderService.getRootFolder(userId);
        List<FolderEntity> children = folderService.listChildren(userId, root.getId());
        return Map.of("root", root, "children", children);
    }

    @PostMapping
    public FolderEntity createFolder(@Valid @RequestBody CreateFolderRequest req) {
        return folderService.createChildFolder(UserContext.requireUserId(), req.parentId(), req.name());
    }

    @GetMapping("/{id}/children")
    public List<FolderEntity> listChildren(@PathVariable("id") long folderId) {
        return folderService.listChildren(UserContext.requireUserId(), folderId);
    }

    @GetMapping("/{id}/contents")
    public FolderService.FolderContents listContents(@PathVariable("id") long folderId) {
        return folderService.listContents(UserContext.requireUserId(), folderId);
    }

    @PatchMapping("/{id}")
    public FolderEntity renameFolder(@PathVariable("id") long folderId,
                                     @Valid @RequestBody RenameFolderRequest req) {
        return folderService.renameFolder(UserContext.requireUserId(), folderId, req.name());
    }

    @PatchMapping("/{id}/move")
    public FolderEntity moveFolder(@PathVariable("id") long folderId,
                                   @Valid @RequestBody MoveFolderRequest req) {
        return folderService.moveFolder(UserContext.requireUserId(), folderId, req.targetParentId());
    }

    @DeleteMapping("/{id}")
    public TrashEntryEntity deleteFolder(@PathVariable("id") long folderId) {
        return trashService.softDeleteFolder(UserContext.requireUserId(), folderId);
    }
}
