package com.disk.core.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.disk.core.entity.OutboxEventEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

public interface OutboxEventMapper extends BaseMapper<OutboxEventEntity> {

    /**
     * 基于短租约（next_retry_at 推进）的原子抢占：
     * 多实例并发扫描同一批 PENDING 事件时，仅返回 1 的实例获得本次投递权；
     * 若该实例在投递完成前宕机，租约到期后事件会自动重新可被扫描重试，避免永久卡在中间状态。
     */
    @Update("UPDATE outbox_events SET next_retry_at = #{leaseUntil}, updated_at = #{now} " +
            "WHERE id = #{id} AND status = 'PENDING' AND next_retry_at <= #{now}")
    int claimForDispatch(@Param("id") long id,
                         @Param("now") LocalDateTime now,
                         @Param("leaseUntil") LocalDateTime leaseUntil);
}
