package com.disk.core.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.disk.core.entity.PhysicalFileEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface PhysicalFileMapper extends BaseMapper<PhysicalFileEntity> {

    /**
     * 在增加新引用或判定引用归零删除前，对 physical_files 行加排他锁串行化，
     * 彻底消除“秒传/去重命中”与“引用归零物理删除”之间的并发竞态。
     */
    @Select("SELECT * FROM physical_files WHERE id = #{id} FOR UPDATE")
    PhysicalFileEntity selectByIdForUpdate(@Param("id") long id);

    @Select("SELECT * FROM physical_files WHERE sha256 = #{sha256} FOR UPDATE")
    PhysicalFileEntity selectBySha256ForUpdate(@Param("sha256") String sha256);
}
