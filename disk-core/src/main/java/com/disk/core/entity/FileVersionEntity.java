package com.disk.core.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("file_versions")
public class FileVersionEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long fileId;
    private Long physicalFileId;
    private String source;
    private Long restoredFromVersionId;
    private LocalDateTime createdAt;
}
