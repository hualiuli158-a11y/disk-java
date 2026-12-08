package com.disk.core.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("physical_files")
public class PhysicalFileEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String sha256;
    private Long size;
    private String storageKey;
    private String thumbnailKey;
    private LocalDateTime createdAt;
}
