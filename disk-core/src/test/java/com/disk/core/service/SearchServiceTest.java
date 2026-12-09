package com.disk.core.service;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.mapper.CatalogQueryMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SearchServiceTest {

    @Mock
    private CatalogQueryMapper catalogQueryMapper;

    @InjectMocks
    private SearchService searchService;

    @Test
    void shouldDelegateToSqlPaginationWithEscapedLikePattern() {
        LocalDateTime now = LocalDateTime.now();

        CatalogQueryMapper.CatalogRow fileRow = new CatalogQueryMapper.CatalogRow();
        fileRow.setId(20L);
        fileRow.setType("file");
        fileRow.setParentId(1L);
        fileRow.setName("100%_report.md");
        fileRow.setSize(512L);
        fileRow.setSha256("e".repeat(64));
        fileRow.setCreatedAt(now.minusDays(1));
        fileRow.setUpdatedAt(now);

        CatalogQueryMapper.CatalogRow folderRow = new CatalogQueryMapper.CatalogRow();
        folderRow.setId(10L);
        folderRow.setType("folder");
        folderRow.setParentId(1L);
        folderRow.setName("100%_archive");
        folderRow.setCreatedAt(now.minusDays(2));
        folderRow.setUpdatedAt(now.minusHours(1));

        String expectedPattern = "%100/%/_%";
        when(catalogQueryMapper.countSearchFolders(1L, expectedPattern)).thenReturn(1L);
        when(catalogQueryMapper.countSearchFiles(1L, expectedPattern)).thenReturn(1L);
        when(catalogQueryMapper.selectSearchPage(1L, expectedPattern, "all", "updated_at", "desc", 10, 0L))
                .thenReturn(List.of(fileRow, folderRow));

        SearchService.SearchResult res = searchService.search(1L, "100%_", "all", 1, 10, "updated_at", "desc");

        assertThat(res.total()).isEqualTo(2);
        assertThat(res.totalPages()).isEqualTo(1);
        assertThat(res.items()).hasSize(2);
        assertThat(res.items().get(0).type()).isEqualTo("file");
        assertThat(res.items().get(0).size()).isEqualTo(512L);
        assertThat(res.items().get(1).type()).isEqualTo("folder");
        verify(catalogQueryMapper).selectSearchPage(
                eq(1L), eq(expectedPattern), eq("all"), eq("updated_at"), eq("desc"), eq(10), eq(0L));
    }

    @Test
    void shouldEscapeWildcardAndEscapeCharacters() {
        assertThat(SearchService.toSafeLikeContainsPattern("a%b_c/d"))
                .isEqualTo("%a/%b/_c//d%");
    }

    @Test
    void shouldRejectBlankOrOverlongQuery() {
        assertThatThrownBy(() -> searchService.search(1L, "   ", "all", 1, 20, null, null))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.BAD_REQUEST);

        assertThatThrownBy(() -> searchService.search(1L, "x".repeat(SearchService.MAX_QUERY_LENGTH + 1), "all", 1, 20, null, null))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.BAD_REQUEST);
    }
}
