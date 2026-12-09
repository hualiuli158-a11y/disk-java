package com.disk.core.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("folders")
public class FolderEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    @JsonProperty("user_id")
    private Long userId;
    @JsonProperty("parent_id")
    private Long parentId;
    private String name;
    @JsonProperty("deletion_key")
    private String deletionKey;
    @JsonProperty("trash_id")
    private Long trashId;
    @JsonProperty("deleted_at")
    private LocalDateTime deletedAt;
    @JsonProperty("created_at")
    private LocalDateTime createdAt;
    @JsonProperty("updated_at")
    private LocalDateTime updatedAt;
}
