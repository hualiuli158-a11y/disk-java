package com.disk.core.controller;

import com.disk.common.auth.UserContext;
import com.disk.core.entity.TrashEntryEntity;
import com.disk.core.service.TrashService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/trash")
@RequiredArgsConstructor
public class TrashController {

    private final TrashService trashService;

    @GetMapping
    public List<TrashEntryEntity> listTrash() {
        return trashService.listTrash(UserContext.requireUserId());
    }

    @PostMapping("/{id}/restore")
    public Map<String, Object> restore(@PathVariable("id") long trashId) {
        trashService.restore(UserContext.requireUserId(), trashId);
        return Map.of("restored", true, "trash_id", trashId);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> permanentlyDelete(@PathVariable("id") long trashId) {
        int enqueued = trashService.permanentlyDelete(UserContext.requireUserId(), trashId);
        return Map.of("deleted", true, "trash_id", trashId, "enqueued_object_cleanups", enqueued);
    }
}
