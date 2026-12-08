package com.disk.core.controller;

import com.disk.common.auth.UserContext;
import com.disk.core.cache.FileMetadataCache;
import com.disk.core.entity.FileEntity;
import com.disk.core.entity.TrashEntryEntity;
import com.disk.core.service.FileService;
import com.disk.core.service.TrashService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
@RequestMapping("/api/files")
@RequiredArgsConstructor
public class FileController {

    private final FileService fileService;
    private final TrashService trashService;

    public record InstantUploadRequest(@NotNull Long folderId, @NotBlank String name, @NotBlank String sha256) {}
    public record RenameFileRequest(@NotBlank String name) {}
    public record MoveFileRequest(@NotNull Long targetFolderId) {}

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public FileService.UploadResult uploadFile(@RequestParam("folder_id") long folderId,
                                               @RequestParam("file") MultipartFile file) {
        return fileService.upload(UserContext.requireUserId(), folderId, file);
    }

    @PostMapping("/instant")
    public ResponseEntity<Map<String, Object>> instantUpload(@Valid @RequestBody InstantUploadRequest req) {
        return fileService.tryInstantUpload(UserContext.requireUserId(), req.folderId(), req.name(), req.sha256())
                .<ResponseEntity<Map<String, Object>>>map(res -> ResponseEntity.ok(Map.of(
                        "hit", true,
                        "file", res
                )))
                .orElseGet(() -> ResponseEntity.ok(Map.of("hit", false)));
    }

    @GetMapping("/{id}/download")
    public void downloadFile(@PathVariable("id") long fileId,
                             HttpServletRequest request,
                             HttpServletResponse response) throws IOException {
        FileMetadataCache.FileDownloadMeta meta = fileService.getDownloadMeta(UserContext.requireUserId(), fileId);
        String etag = "\"" + meta.sha256() + "\"";
        String ifNoneMatch = request.getHeader(HttpHeaders.IF_NONE_MATCH);
        if (etag.equals(ifNoneMatch)) {
            response.setStatus(HttpStatus.NOT_MODIFIED.value());
            return;
        }

        response.setStatus(HttpStatus.OK.value());
        response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        response.setHeader(HttpHeaders.ETAG, etag);
        response.setContentLengthLong(meta.size());
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(meta.name(), StandardCharsets.UTF_8)
                .build();
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition.toString());

        fileService.streamDownload(meta, response.getOutputStream());
    }

    @PatchMapping("/{id}")
    public FileEntity renameFile(@PathVariable("id") long fileId,
                                 @Valid @RequestBody RenameFileRequest req) {
        return fileService.renameFile(UserContext.requireUserId(), fileId, req.name());
    }

    @PatchMapping("/{id}/move")
    public FileEntity moveFile(@PathVariable("id") long fileId,
                               @Valid @RequestBody MoveFileRequest req) {
        return fileService.moveFile(UserContext.requireUserId(), fileId, req.targetFolderId());
    }

    @DeleteMapping("/{id}")
    public TrashEntryEntity deleteFile(@PathVariable("id") long fileId) {
        return trashService.softDeleteFile(UserContext.requireUserId(), fileId);
    }
}
