package com.disk.core.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.disk.core.entity.FileVersionEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface FileVersionMapper extends BaseMapper<FileVersionEntity> {

    /**
     * 物理块回收前的锁定当前读历史版本存在性探测（返回非 null 表示仍存在版本引用）。
     */
    @Select("SELECT id FROM file_versions WHERE physical_file_id = #{physicalFileId} LIMIT 1 FOR UPDATE")
    Long findAnyIdByPhysicalFileIdForUpdate(@Param("physicalFileId") long physicalFileId);
}
