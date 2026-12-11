package com.disk.core.controller;

import com.disk.common.auth.JwtService;
import com.disk.common.auth.UserContext;
import com.disk.core.cache.FileMetadataCache;
import com.disk.core.service.FileService;
import com.disk.core.service.FileVersionService;
import com.disk.core.service.FolderService;
import com.disk.core.service.SearchService;
import com.disk.core.service.TrashService;
import com.disk.core.config.JacksonTimeConfig;
import com.disk.core.web.GlobalExceptionHandler;
import com.disk.core.web.JwtAuthInterceptor;
import com.disk.core.web.RequestTraceFilter;
import com.disk.core.web.WebMvcConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 控制器与 Web 拦截链路契约测试：
 * 覆盖 JWT 鉴权拦截与 ThreadLocal 清理、统一异常 JSON 格式、ETag 304 协商缓存、If-Match 乐观锁头及 snake_case 字段对齐。
 */
@WebMvcTest(controllers = {FileController.class, FolderController.class, SearchController.class})
@Import({WebMvcConfig.class, JwtAuthInterceptor.class, RequestTraceFilter.class, GlobalExceptionHandler.class,
        JacksonTimeConfig.class, ControllerContractWebMvcTest.TestAuthConfig.class})
class ControllerContractWebMvcTest {

    @TestConfiguration
    static class TestAuthConfig {
        @Bean
        JwtService jwtService() {
            return new JwtService("0123456789abcdef0123456789abcdef", "disk", Duration.ofHours(1));
        }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;

    @MockBean private FileService fileService;
    @MockBean private FileVersionService fileVersionService;
    @MockBean private FolderService folderService;
    @MockBean private SearchService searchService;
    @MockBean private TrashService trashService;

    @Test
    void shouldReturn401WithStandardErrorBodyWhenBearerTokenMissing() throws Exception {
        mockMvc.perform(get("/api/folders/1/contents"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists(RequestTraceFilter.HEADER_REQUEST_ID))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.msg").isNotEmpty())
                .andExpect(jsonPath("$.error").isNotEmpty());
    }

    @Test
    void shouldReturn304NotModifiedWhenDownloadEtagMatchesAndClearUserContext() throws Exception {
        String token = jwtService.generateToken(42L, "alice");
        String sha = "f".repeat(64);
        FileMetadataCache.FileDownloadMeta meta =
                new FileMetadataCache.FileDownloadMeta(99L, 42L, "notes.md", "blobs/ff/notes", sha, 128L,
                        LocalDateTime.of(2026, 12, 10, 0, 0));
        when(fileService.getDownloadMeta(42L, 99L)).thenReturn(meta);

        mockMvc.perform(get("/api/files/99/download")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header(HttpHeaders.IF_NONE_MATCH, "\"" + sha + "\""))
                .andExpect(status().isNotModified())
                .andExpect(header().string(HttpHeaders.ETAG, "\"" + sha + "\""))
                .andExpect(header().exists(HttpHeaders.LAST_MODIFIED))
                .andExpect(header().string("X-File-SHA256", sha));

        verify(fileService, never()).streamDownload(eq(meta), org.mockito.ArgumentMatchers.any());
        // 确保请求结束后 ThreadLocal 已清理干净
        assertThat(UserContext.get()).isNull();
    }

    @Test
    void shouldEnforceIfMatchAndSerializeSnakeCaseFieldsOnContentUpdateAndSearch() throws Exception {
        String token = jwtService.generateToken(42L, "alice");
        String oldSha = "1".repeat(64);
        String newSha = "2".repeat(64);
        byte[] body = "# Title".getBytes(StandardCharsets.UTF_8);

        doThrow(new com.disk.common.exception.BizException(
                com.disk.common.exception.ErrorCode.PRECONDITION_REQUIRED, "缺少 If-Match"))
                .when(fileVersionService).parseStrongSha256Etag(null);

        mockMvc.perform(put("/api/files/99/content")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(body))
                .andExpect(status().isPreconditionRequired())
                .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"));

        when(fileVersionService.parseStrongSha256Etag("\"" + oldSha + "\"")).thenReturn(oldSha);
        when(fileVersionService.updateFileContent(42L, 99L, oldSha, body, true))
                .thenReturn(new FileVersionService.UpdateContentResult(
                        99L, "notes.md", body.length, newSha, LocalDateTime.of(2026, 12, 10, 0, 0)));

        mockMvc.perform(put("/api/files/99/content?create_version=true")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header(HttpHeaders.IF_MATCH, "\"" + oldSha + "\"")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ETAG, "\"" + newSha + "\""))
                .andExpect(jsonPath("$.sha256").value(newSha))
                .andExpect(jsonPath("$.updated_at", endsWith("Z")));

        when(folderService.resolveFolderPaths(42L, List.of(10L, 20L)))
                .thenReturn(Map.of("10", "我的空间 / 笔记", "20", "我的空间 / 笔记 / 2026"));

        mockMvc.perform(get("/api/folders/paths?ids=10,20")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['10']").value("我的空间 / 笔记"))
                .andExpect(jsonPath("$.paths['20']").value("我的空间 / 笔记 / 2026"));

        when(fileService.probeOrCompleteInstantUpload(42L, 1L, "secret.pdf", newSha, null, null))
                .thenReturn(FileService.InstantUploadDecision.challenge(
                        new com.disk.core.service.InstantUploadChallengeService.ChallengeView("tok-1", 128L, 1024, "nonce-1")));

        mockMvc.perform(post("/api/files/instant")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"folder_id\":1,\"name\":\"secret.pdf\",\"sha256\":\"" + newSha + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hit").value(false))
                .andExpect(jsonPath("$.challenge_required").value(true))
                .andExpect(jsonPath("$.challenge.token").value("tok-1"))
                .andExpect(jsonPath("$.challenge.offset").value(128))
                .andExpect(jsonPath("$.challenge.length").value(1024));

        when(searchService.search(42L, "notes", null, 1, 50, null, null))
                .thenReturn(new SearchService.SearchResult(
                        List.of(new SearchService.SearchItem(
                                99L, "file", 1L, "notes.md", 7L, newSha,
                                LocalDateTime.of(2026, 12, 9, 0, 0),
                                LocalDateTime.of(2026, 12, 10, 0, 0))),
                        1, 50, 1L, 1L, "notes", "all", "updated_at", "desc"
                ));

        mockMvc.perform(get("/api/search?q=notes")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page_size").value(50))
                .andExpect(jsonPath("$.total_pages").value(1))
                .andExpect(jsonPath("$.items[0].parent_id").value(1));
    }
}
