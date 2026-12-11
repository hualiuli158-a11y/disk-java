package com.disk.core.controller;

import com.disk.common.auth.UserContext;
import com.disk.core.cache.FileMetadataCache;
import com.disk.core.entity.FileEntity;
import com.disk.core.entity.TrashEntryEntity;
import com.disk.core.service.FileService;
import com.disk.core.service.FileVersionService;
import com.disk.core.service.TrashService;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

@Tag(name = "3. 文件管理", description = "文件上传、SHA-256 秒传、流式下载、在线编辑、版本管理、重命名、移动及软删除")
@RestController
@RequestMapping("/api/files")
@RequiredArgsConstructor
public class FileController {

    private final FileService fileService;
    private final FileVersionService fileVersionService;
    private final TrashService trashService;

    public record InstantUploadRequest(
            @NotNull @JsonProperty("folder_id") @JsonAlias("folderId") Long folderId,
            @NotBlank String name,
            @NotBlank String sha256,
            @JsonProperty("challenge_token") @JsonAlias("challengeToken") String challengeToken,
            @JsonProperty("proof_sha256") @JsonAlias("proofSha256") String proofSha256
    ) {}
    public record RenameFileRequest(@NotBlank String name) {}
    public record MoveFileRequest(
            @NotNull @JsonProperty("folder_id") @JsonAlias({"targetFolderId", "target_folder_id"}) Long targetFolderId
    ) {}

    @Operation(summary = "上传文件", description = "支持并发限流、配额预扣与内容去重秒传")
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public FileService.UploadResult uploadFile(@RequestParam("folder_id") long folderId, @RequestParam("file") MultipartFile file) {
        return fileService.upload(UserContext.requireUserId(), folderId, file);
    }

    @Operation(summary = "哈希秒传探测与持有性证明提交", description = "首次传入 SHA-256 获取随机区间挑战，二次提交分片证明校验通过后零流量完成上传")
    @PostMapping("/instant")
    public ResponseEntity<FileService.InstantUploadDecision> instantUpload(@Valid @RequestBody InstantUploadRequest req) {
        FileService.InstantUploadDecision decision = fileService.probeOrCompleteInstantUpload(
                UserContext.requireUserId(),
                req.folderId(),
                req.name(),
                req.sha256(),
                req.challengeToken(),
                req.proofSha256()
        );
        return ResponseEntity.ok(decision);
    }

    @Operation(summary = "流式下载文件", description = "支持 ETag/If-None-Match 304 协商缓存与文本类 Gzip 压缩")
    @GetMapping("/{id}/download")
    public void downloadFile(@PathVariable("id") long fileId, HttpServletRequest request, HttpServletResponse response) throws IOException {
        FileMetadataCache.FileDownloadMeta meta = fileService.getDownloadMeta(UserContext.requireUserId(), fileId);
        String etag = "\"" + meta.sha256() + "\"";
        String ifNoneMatch = request.getHeader(HttpHeaders.IF_NONE_MATCH);
        response.setHeader(HttpHeaders.ETAG, etag);
        response.setHeader("X-File-SHA256", meta.sha256());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-cache");
        if (meta.updatedAt() != null) {
            response.setHeader(HttpHeaders.LAST_MODIFIED,
                    DateTimeFormatter.RFC_1123_DATE_TIME.format(meta.updatedAt().atOffset(ZoneOffset.UTC)));
        }
        if (ifNoneMatch != null && etag.equals(ifNoneMatch.trim())) {
            response.setStatus(HttpStatus.NOT_MODIFIED.value());
            return;
        }

        response.setStatus(HttpStatus.OK.value());
        response.setContentType(resolveDownloadContentType(meta.name()));
        response.setContentLengthLong(meta.size());
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(meta.name(), StandardCharsets.UTF_8)
                .build();
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition.toString());

        fileService.streamDownload(meta, response.getOutputStream());
    }

    private String resolveDownloadContentType(String fileName) {
        if (fileName == null) {
            return MediaType.APPLICATION_OCTET_STREAM_VALUE;
        }
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) {
            return "text/markdown; charset=utf-8";
        }
        if (lower.endsWith(".csv")) {
            return "text/csv; charset=utf-8";
        }
        if (lower.endsWith(".json")) {
            return "application/json; charset=utf-8";
        }
        if (lower.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (lower.endsWith(".txt") || lower.endsWith(".log") || lower.endsWith(".yml") || lower.endsWith(".yaml")
                || lower.endsWith(".xml") || lower.endsWith(".html") || lower.endsWith(".css")
                || lower.endsWith(".js") || lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".jsx")
                || lower.endsWith(".java") || lower.endsWith(".go") || lower.endsWith(".py")
                || lower.endsWith(".c") || lower.endsWith(".cpp") || lower.endsWith(".h") || lower.endsWith(".sh")
                || lower.endsWith(".sql") || lower.endsWith(".ini") || lower.endsWith(".conf")) {
            return "text/plain; charset=utf-8";
        }
        return MediaType.APPLICATION_OCTET_STREAM_VALUE;
    }

    @Operation(summary = "重命名文件")
    @PatchMapping("/{id}")
    public FileEntity renameFile(@PathVariable("id") long fileId, @Valid @RequestBody RenameFileRequest req) {
        return fileService.renameFile(UserContext.requireUserId(), fileId, req.name());
    }

    @Operation(summary = "移动文件到目标目录")
    @PatchMapping("/{id}/move")
    public FileEntity moveFile(@PathVariable("id") long fileId, @Valid @RequestBody MoveFileRequest req) {
        return fileService.moveFile(UserContext.requireUserId(), fileId, req.targetFolderId());
    }

    @Operation(summary = "在线更新文本文件正文", description = "使用 If-Match 强 ETag 乐观锁防并发覆盖，可选创建历史版本快照")
    @PutMapping("/{id}/content")
    public ResponseEntity<FileVersionService.UpdateContentResult> updateFileContent(
            @PathVariable("id") long fileId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestParam(value = "create_version", defaultValue = "false") boolean createVersion,
            HttpServletRequest request) throws IOException {
        String expectedSha256 = fileVersionService.parseStrongSha256Etag(ifMatch);
        byte[] bodyBytes;
        try (InputStream in = request.getInputStream()) {
            // 多读 1 字节用于精准识别超限（413）
            bodyBytes = in.readNBytes((int) FileVersionService.MAX_EDITABLE_TEXT_BYTES + 1);
        }
        FileVersionService.UpdateContentResult result = fileVersionService.updateFileContent(
                UserContext.requireUserId(), fileId, expectedSha256, bodyBytes, createVersion);
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, "\"" + result.sha256() + "\"")
                .cacheControl(CacheControl.noStore())
                .body(result);
    }

    @Operation(summary = "查询文件历史版本列表")
    @GetMapping("/{id}/versions")
    public Map<String, List<FileVersionService.FileVersionItem>> listFileVersions(@PathVariable("id") long fileId) {
        List<FileVersionService.FileVersionItem> items =
                fileVersionService.listFileVersions(UserContext.requireUserId(), fileId);
        return Map.of("items", items);
    }

    @Operation(summary = "流式下载指定历史版本")
    @GetMapping("/{id}/versions/{version_id}/download")
    public void downloadFileVersion(@PathVariable("id") long fileId,
                                    @PathVariable("version_id") long versionId,
                                    HttpServletResponse response) throws IOException {
        FileVersionService.VersionDownloadMeta meta =
                fileVersionService.getVersionDownloadMeta(UserContext.requireUserId(), fileId, versionId);
        response.setStatus(HttpStatus.OK.value());
        response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        response.setContentLengthLong(meta.size());
        response.setHeader(HttpHeaders.ETAG, "\"" + meta.sha256() + "\"");
        response.setHeader("X-File-SHA256", meta.sha256());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (meta.updatedAt() != null) {
            response.setHeader(HttpHeaders.LAST_MODIFIED,
                    DateTimeFormatter.RFC_1123_DATE_TIME.format(meta.updatedAt().atOffset(ZoneOffset.UTC)));
        }
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(meta.name(), StandardCharsets.UTF_8)
                .build();
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition.toString());

        fileVersionService.streamVersionDownload(meta, response.getOutputStream());
    }

    @Operation(summary = "将指定历史版本恢复为当前版本")
    @PostMapping("/{id}/versions/{version_id}/restore")
    public ResponseEntity<FileVersionService.UpdateContentResult> restoreFileVersion(
            @PathVariable("id") long fileId,
            @PathVariable("version_id") long versionId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        String expectedSha256 = fileVersionService.parseStrongSha256Etag(ifMatch);
        FileVersionService.UpdateContentResult result = fileVersionService.restoreFileVersion(
                UserContext.requireUserId(), fileId, versionId, expectedSha256);
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, "\"" + result.sha256() + "\"")
                .cacheControl(CacheControl.noStore())
                .body(result);
    }

    @Operation(summary = "软删除文件至回收站")
    @DeleteMapping("/{id}")
    public TrashEntryEntity deleteFile(@PathVariable("id") long fileId) {
        return trashService.softDeleteFile(UserContext.requireUserId(), fileId);
    }
}
