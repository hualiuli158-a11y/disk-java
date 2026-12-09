package com.disk.core.service;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.entity.FileEntity;
import com.disk.core.entity.FolderEntity;
import com.disk.core.entity.PhysicalFileEntity;
import com.disk.core.mapper.FileMapper;
import com.disk.core.mapper.FolderMapper;
import com.disk.core.mapper.PhysicalFileMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SearchServiceTest {

    @Mock private FolderMapper folderMapper;
    @Mock private FileMapper fileMapper;
    @Mock private PhysicalFileMapper physicalFileMapper;

    @InjectMocks
    private SearchService searchService;

    @Test
    void shouldReturnMergedSortedPaginatedSearchResults() {
        LocalDateTime now = LocalDateTime.now();

        FolderEntity folder = new FolderEntity();
        folder.setId(10L);
        folder.setParentId(1L);
        folder.setName("report-2026");
        folder.setCreatedAt(now.minusDays(2));
        folder.setUpdatedAt(now.minusHours(1));

        FileEntity file = new FileEntity();
        file.setId(20L);
        file.setFolderId(1L);
        file.setPhysicalFileId(300L);
        file.setName("report-final.md");
        file.setCreatedAt(now.minusDays(1));
        file.setUpdatedAt(now);

        PhysicalFileEntity physical = new PhysicalFileEntity();
        physical.setId(300L);
        physical.setSize(512L);
        physical.setSha256("e".repeat(64));

        when(folderMapper.selectList(any())).thenReturn(List.of(folder));
        when(fileMapper.selectList(any())).thenReturn(List.of(file));
        when(physicalFileMapper.selectBatchIds(any())).thenReturn(List.of(physical));

        SearchService.SearchResult res = searchService.search(1L, "report", "all", 1, 10, "updated_at", "desc");

        assertThat(res.total()).isEqualTo(2);
        assertThat(res.totalPages()).isEqualTo(1);
        assertThat(res.items()).hasSize(2);
        // 按 updated_at desc 排序，file 排在最前
        assertThat(res.items().get(0).type()).isEqualTo("file");
        assertThat(res.items().get(0).size()).isEqualTo(512L);
        assertThat(res.items().get(1).type()).isEqualTo("folder");
    }

    @Test
    void shouldRejectBlankQuery() {
        assertThatThrownBy(() -> searchService.search(1L, "   ", "all", 1, 20, null, null))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.BAD_REQUEST);
    }
}
