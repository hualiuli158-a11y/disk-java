package com.disk.core.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.disk.core.entity.UserEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

public interface UserMapper extends BaseMapper<UserEntity> {

    /**
     * 原子条件扣减配额，防止并发超扣（返回 1 表示扣减成功，0 表示配额不足）。
     */
    @Update("UPDATE users SET used_quota = used_quota + #{delta} " +
            "WHERE id = #{userId} AND used_quota + #{delta} <= quota_limit")
    int incrementQuotaIfEnough(@Param("userId") long userId, @Param("delta") long delta);

    /**
     * 原子返还已用配额（永久删除文件时调用，防减成负数）。
     */
    @Update("UPDATE users SET used_quota = GREATEST(0, used_quota - #{delta}) WHERE id = #{userId}")
    int decrementQuotaSafely(@Param("userId") long userId, @Param("delta") long delta);
}
