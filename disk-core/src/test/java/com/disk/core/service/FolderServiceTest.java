package com.disk.core.service;

import com.disk.common.exception.BizException;
import com.disk.common.exception.ErrorCode;
import com.disk.core.cache.RootFolderCache;
import com.disk.core.entity.FolderEntity;
import com.disk.core.mapper.FileMapper;
import com.disk.core.mapper.FolderMapper;
import com.disk.core.mapper.PhysicalFileMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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
