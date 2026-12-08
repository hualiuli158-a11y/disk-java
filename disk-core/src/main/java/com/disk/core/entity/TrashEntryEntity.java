package com.disk.core.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("trash_entries")
public class TrashEntryEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String resourceType;
    private Long resourceId;
    private Long originalParentId;
    private String name;
    private LocalDateTime trashedAt;
    private LocalDateTime expiresAt;
}
