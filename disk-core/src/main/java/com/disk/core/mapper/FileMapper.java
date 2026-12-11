package com.disk.core.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.disk.core.entity.FileEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

public interface FileMapper extends BaseMapper<FileEntity> {

    /**
     * 当前读并加行级排他锁，防止 MySQL RR 隔离级别下并发 If-Match 编辑读到旧快照造成更新丢失。
     */
    @Select("SELECT * FROM files WHERE id = #{fileId} AND user_id = #{userId} AND deletion_key = '' FOR UPDATE")
    FileEntity selectActiveForUpdate(@Param("userId") long userId, @Param("fileId") long fileId);

    /**
     * 基于旧 physical_file_id 的原子 CAS 条件更新，双重保障 If-Match 乐观锁语义。
     */
    @Update("UPDATE files SET physical_file_id = #{newPhysicalId}, updated_at = #{updatedAt} " +
            "WHERE id = #{fileId} AND user_id = #{userId} AND deletion_key = '' " +
            "AND physical_file_id = #{expectedPhysicalId}")
    int compareAndSwapPhysicalFile(@Param("fileId") long fileId,
                                   @Param("userId") long userId,
                                   @Param("expectedPhysicalId") long expectedPhysicalId,
                                   @Param("newPhysicalId") long newPhysicalId,
                                   @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * 物理块回收前的锁定当前读存在性探测（LIMIT 1 FOR UPDATE，O(1) 停止且兼容标准 SQL 行级加锁语法），
     * 避免 MVCC 快照读漏看并发刚插入的新文件引用。返回非 null 表示仍存在引用。
     */
    @Select("SELECT id FROM files WHERE physical_file_id = #{physicalFileId} LIMIT 1 FOR UPDATE")
    Long findAnyIdByPhysicalFileIdForUpdate(@Param("physicalFileId") long physicalFileId);
}
