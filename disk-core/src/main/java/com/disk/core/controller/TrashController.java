package com.disk.core.controller;

import com.disk.common.auth.UserContext;
import com.disk.core.entity.TrashEntryEntity;
import com.disk.core.service.TrashService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@Tag(name = "4. 回收站管理", description = "查看回收站、恢复已删文件/目录及永久清理")
@RestController
@RequestMapping("/api/trash")
@RequiredArgsConstructor
public class TrashController {

    private final TrashService trashService;

    @Operation(summary = "查询当前用户的回收站列表")
    @GetMapping
    public List<TrashEntryEntity> listTrash() {
        return trashService.listTrash(UserContext.requireUserId());
    }

    @Operation(summary = "恢复回收站条目")
    @PostMapping("/{id}/restore")
    public Map<String, Object> restore(@PathVariable("id") long trashId) {
        trashService.restore(UserContext.requireUserId(), trashId);
        return Map.of("restored", true, "trash_id", trashId);
    }

    @Operation(summary = "永久删除回收站条目", description = "硬删元数据、返还配额，并在物理引用归零时异步清理底层对象")
    @DeleteMapping("/{id}")
    public Map<String, Object> permanentlyDelete(@PathVariable("id") long trashId) {
        int enqueued = trashService.permanentlyDelete(UserContext.requireUserId(), trashId);
        return Map.of("deleted", true, "trash_id", trashId, "enqueued_object_cleanups", enqueued);
    }
}
