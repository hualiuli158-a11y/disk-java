package com.disk.core.service;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.cache.RootFolderCache;
import com.disk.core.entity.FolderEntity;
import com.disk.core.mapper.CatalogQueryMapper;
import com.disk.core.mapper.FileMapper;
import com.disk.core.mapper.FolderMapper;
import com.disk.core.mapper.PhysicalFileMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FolderServiceTest {

    @Mock
    private FolderMapper folderMapper;
    @Mock
    private FileMapper fileMapper;
    @Mock
    private PhysicalFileMapper physicalFileMapper;
    @Mock
    private CatalogQueryMapper catalogQueryMapper;
    @Mock
    private RootFolderCache rootFolderCache;

    @InjectMocks
    private FolderService folderService;

    @Test
    void shouldRejectMovingFolderIntoItsOwnSubtree() {
        long userId = 1L;
        // 树结构: root(1) -> folderA(10) -> folderB(20) -> folderC(30)
        FolderEntity folderA = folder(10L, userId, 1L, "A");
        FolderEntity folderB = folder(20L, userId, 10L, "B");
        FolderEntity folderC = folder(30L, userId, 20L, "C");

        when(folderMapper.selectOne(any())).thenReturn(folderA, folderC);
        when(folderMapper.selectById(20L)).thenReturn(folderB);

        assertThatThrownBy(() -> folderService.moveFolder(userId, 10L, 30L))
                .isInstanceOf(BizException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.BAD_REQUEST);
    }

    @Test
    void shouldUseSqlPaginationAndShortCircuitOutOfRangePages() {
        long userId = 1L;
        when(folderMapper.selectOne(any())).thenReturn(folder(1L, userId, null, "root"));
        when(folderMapper.selectCount(any())).thenReturn(1L);
        when(fileMapper.selectCount(any())).thenReturn(2L);

        CatalogQueryMapper.CatalogRow row = new CatalogQueryMapper.CatalogRow();
        row.setId(10L);
        row.setType("folder");
        row.setParentId(1L);
        row.setName("docs");
        when(catalogQueryMapper.selectFolderContentsPage(userId, 1L, "name", "asc", 2, 0L))
                .thenReturn(List.of(row));

        FolderService.FolderContentsPage page1 = folderService.listContentsPage(userId, 1L, 1, 2, "name", "asc");
        assertThat(page1.total()).isEqualTo(3L);
        assertThat(page1.totalPages()).isEqualTo(2L);
        assertThat(page1.items()).hasSize(1);

        // 超出总页数时应直接返回空页，不再下发 UNION ALL 查询
        FolderService.FolderContentsPage page5 = folderService.listContentsPage(userId, 1L, 5, 2, "name", "asc");
        assertThat(page5.items()).isEmpty();
        verify(catalogQueryMapper, never()).selectFolderContentsPage(userId, 1L, "name", "asc", 2, 8L);
    }

    @Test
    void shouldBatchResolveFolderPathsToRoot() {
        long userId = 1L;
        FolderEntity root = folder(1L, userId, null, "root");
        FolderEntity projects = folder(10L, userId, 1L, "项目资料");
        FolderEntity year = folder(20L, userId, 10L, "2026");

        when(folderMapper.selectList(any()))
                .thenReturn(List.of(year))
                .thenReturn(List.of(projects))
                .thenReturn(List.of(root));

        var paths = folderService.resolveFolderPaths(userId, List.of(20L));
        assertThat(paths).containsEntry("20", "我的空间 / 项目资料 / 2026");
    }

    private FolderEntity folder(long id, long userId, Long parentId, String name) {
        FolderEntity f = new FolderEntity();
        f.setId(id);
        f.setUserId(userId);
        f.setParentId(parentId);
        f.setName(name);
        f.setDeletionKey("");
        return f;
    }
}
