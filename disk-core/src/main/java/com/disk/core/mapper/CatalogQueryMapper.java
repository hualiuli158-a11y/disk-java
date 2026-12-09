package com.disk.core.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 目录浏览与全局搜索的联合读模型 Mapper：
 * 将原本在 JVM 内存全量拉取后排序切片的逻辑下推至 MySQL（UNION ALL + ORDER BY + LIMIT/OFFSET），
 * 避免单用户文件数上万时的内存膨胀与 Full GC 压力。
 */
@Mapper
public interface CatalogQueryMapper {

    @Data
    class CatalogRow {
        private Long id;
        private String type;
        private Long parentId;
        private String name;
        private Long size;
        private String sha256;
        private LocalDateTime createdAt;
        private LocalDateTime updatedAt;
    }

    @Select("""
            <script>
            SELECT combined.id AS id,
                   combined.type AS type,
                   combined.parent_id AS parentId,
                   combined.name AS name,
                   combined.size AS size,
                   combined.sha256 AS sha256,
                   combined.created_at AS createdAt,
                   combined.updated_at AS updatedAt
            FROM (
                SELECT fi.id AS id,
                       'file' AS type,
                       1 AS type_rank,
                       fi.folder_id AS parent_id,
                       fi.name AS name,
                       COALESCE(pf.size, 0) AS size,
                       COALESCE(pf.size, 0) AS sort_size,
                       COALESCE(pf.sha256, '') AS sha256,
                       fi.created_at AS created_at,
                       fi.updated_at AS updated_at
                FROM files fi
                LEFT JOIN physical_files pf ON pf.id = fi.physical_file_id
                WHERE fi.user_id = #{userId}
                  AND fi.folder_id = #{folderId}
                  AND fi.deletion_key = ''
                UNION ALL
                SELECT f.id AS id,
                       'folder' AS type,
                       0 AS type_rank,
                       f.parent_id AS parent_id,
                       f.name AS name,
                       NULL AS size,
                       -1 AS sort_size,
                       NULL AS sha256,
                       f.created_at AS created_at,
                       f.updated_at AS updated_at
                FROM folders f
                WHERE f.user_id = #{userId}
                  AND f.parent_id = #{folderId}
                  AND f.deletion_key = ''
            ) combined
            ORDER BY combined.type_rank ASC,
            <choose>
                <when test="sort == 'size'">combined.sort_size</when>
                <when test="sort == 'created_at'">combined.created_at</when>
                <when test="sort == 'updated_at'">combined.updated_at</when>
                <otherwise>LOWER(combined.name)</otherwise>
            </choose>
            <choose>
                <when test="order == 'desc'">DESC</when>
                <otherwise>ASC</otherwise>
            </choose>,
            combined.id ASC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<CatalogRow> selectFolderContentsPage(@Param("userId") long userId,
                                              @Param("folderId") long folderId,
                                              @Param("sort") String sort,
                                              @Param("order") String order,
                                              @Param("limit") int limit,
                                              @Param("offset") long offset);

    @Select("""
            SELECT COUNT(*)
            FROM folders f
            WHERE f.user_id = #{userId}
              AND f.parent_id IS NOT NULL
              AND f.deletion_key = ''
              AND f.name LIKE #{likePattern} ESCAPE '/'
            """)
    long countSearchFolders(@Param("userId") long userId,
                            @Param("likePattern") String likePattern);

    @Select("""
            SELECT COUNT(*)
            FROM files fi
            WHERE fi.user_id = #{userId}
              AND fi.deletion_key = ''
              AND fi.name LIKE #{likePattern} ESCAPE '/'
            """)
    long countSearchFiles(@Param("userId") long userId,
                          @Param("likePattern") String likePattern);

    @Select("""
            <script>
            SELECT combined.id AS id,
                   combined.type AS type,
                   combined.parent_id AS parentId,
                   combined.name AS name,
                   combined.size AS size,
                   combined.sha256 AS sha256,
                   combined.created_at AS createdAt,
                   combined.updated_at AS updatedAt
            FROM (
                <if test="type == 'all' or type == 'file'">
                SELECT fi.id AS id,
                       'file' AS type,
                       fi.folder_id AS parent_id,
                       fi.name AS name,
                       COALESCE(pf.size, 0) AS size,
                       COALESCE(pf.size, 0) AS sort_size,
                       COALESCE(pf.sha256, '') AS sha256,
                       fi.created_at AS created_at,
                       fi.updated_at AS updated_at
                FROM files fi
                LEFT JOIN physical_files pf ON pf.id = fi.physical_file_id
                WHERE fi.user_id = #{userId}
                  AND fi.deletion_key = ''
                  AND fi.name LIKE #{likePattern} ESCAPE '/'
                </if>
                <if test="type == 'all'">
                UNION ALL
                </if>
                <if test="type == 'all' or type == 'folder'">
                SELECT f.id AS id,
                       'folder' AS type,
                       f.parent_id AS parent_id,
                       f.name AS name,
                       NULL AS size,
                       -1 AS sort_size,
                       NULL AS sha256,
                       f.created_at AS created_at,
                       f.updated_at AS updated_at
                FROM folders f
                WHERE f.user_id = #{userId}
                  AND f.parent_id IS NOT NULL
                  AND f.deletion_key = ''
                  AND f.name LIKE #{likePattern} ESCAPE '/'
                </if>
            ) combined
            ORDER BY
            <choose>
                <when test="sort == 'name'">LOWER(combined.name)</when>
                <when test="sort == 'size'">combined.sort_size</when>
                <when test="sort == 'created_at'">combined.created_at</when>
                <otherwise>combined.updated_at</otherwise>
            </choose>
            <choose>
                <when test="order == 'asc'">ASC</when>
                <otherwise>DESC</otherwise>
            </choose>,
            combined.id ASC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<CatalogRow> selectSearchPage(@Param("userId") long userId,
                                      @Param("likePattern") String likePattern,
                                      @Param("type") String type,
                                      @Param("sort") String sort,
                                      @Param("order") String order,
                                      @Param("limit") int limit,
                                      @Param("offset") long offset);
}
