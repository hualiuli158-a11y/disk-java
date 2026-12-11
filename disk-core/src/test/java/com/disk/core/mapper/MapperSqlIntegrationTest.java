package com.disk.core.mapper;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.disk.core.entity.OutboxEventEntity;
import com.disk.core.service.SearchService;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 基于 H2（MySQL 兼容模式）的真实 SQL + MyBatis 集成测试：
 * 验证 CatalogQueryMapper（UNION ALL 分页排序、LIKE ESCAPE 通配符转义）、
 * UserMapper（原子条件扣减与非负返还配额）、OutboxEventMapper（多实例租约抢占）的 SQL 语义正确性。
 */
class MapperSqlIntegrationTest {

    private static JdbcTemplate jdbc;
    private static SqlSessionFactory sqlSessionFactory;

    @BeforeAll
    static void initDatabaseAndMyBatis() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.h2.Driver");
        ds.setUrl("jdbc:h2:mem:disk_sql_it;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        ds.setUsername("sa");
        ds.setPassword("");

        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE users (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    username VARCHAR(64) NOT NULL UNIQUE,
                    password VARCHAR(255) NOT NULL,
                    create_time DATETIME NOT NULL,
                    used_quota BIGINT NOT NULL DEFAULT 0,
                    quota_limit BIGINT NOT NULL DEFAULT 0
                )
                """);
        jdbc.execute("""
                CREATE TABLE folders (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    parent_id BIGINT NULL,
                    name VARCHAR(255) NOT NULL,
                    deletion_key VARCHAR(64) NOT NULL DEFAULT '',
                    trash_id BIGINT NULL,
                    deleted_at DATETIME NULL,
                    created_at DATETIME NOT NULL,
                    updated_at DATETIME NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE physical_files (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    sha256 CHAR(64) NOT NULL UNIQUE,
                    size BIGINT NOT NULL,
                    storage_key VARCHAR(512) NOT NULL,
                    thumbnail_key VARCHAR(512) NULL,
                    created_at DATETIME NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE files (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    folder_id BIGINT NOT NULL,
                    physical_file_id BIGINT NOT NULL,
                    name VARCHAR(255) NOT NULL,
                    deletion_key VARCHAR(64) NOT NULL DEFAULT '',
                    trash_id BIGINT NULL,
                    deleted_at DATETIME NULL,
                    created_at DATETIME NOT NULL,
                    updated_at DATETIME NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE outbox_events (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    event_id VARCHAR(64) NOT NULL UNIQUE,
                    event_type VARCHAR(64) NOT NULL,
                    payload TEXT NOT NULL,
                    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
                    retry_count INT NOT NULL DEFAULT 0,
                    next_retry_at DATETIME NOT NULL,
                    last_error VARCHAR(512) NULL,
                    created_at DATETIME NOT NULL,
                    updated_at DATETIME NOT NULL
                )
                """);

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(CatalogQueryMapper.class);
        cfg.addMapper(UserMapper.class);
        cfg.addMapper(OutboxEventMapper.class);
        cfg.addMapper(FileMapper.class);
        cfg.addMapper(PhysicalFileMapper.class);
        cfg.addMapper(FileVersionMapper.class);

        MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
        factoryBean.setDataSource(ds);
        factoryBean.setConfiguration(cfg);
        sqlSessionFactory = factoryBean.getObject();
    }

    @BeforeEach
    void cleanTables() {
        jdbc.execute("DELETE FROM files");
        jdbc.execute("DELETE FROM physical_files");
        jdbc.execute("DELETE FROM folders");
        jdbc.execute("DELETE FROM users");
        jdbc.execute("DELETE FROM outbox_events");
    }

    @Test
    void folderContentsPageSqlShouldRankFoldersBeforeFilesAndPaginate() {
        jdbc.update("INSERT INTO folders (id, user_id, parent_id, name, deletion_key, created_at, updated_at) VALUES " +
                "(1, 7, NULL, 'root', '', '2026-01-01 00:00:00', '2026-01-01 00:00:00'), " +
                "(2, 7, 1, 'zeta-dir', '', '2026-01-02 00:00:00', '2026-01-02 00:00:00'), " +
                "(3, 7, 1, 'Alpha-dir', '', '2026-01-03 00:00:00', '2026-01-03 00:00:00'), " +
                "(4, 7, 1, 'trashed-dir', 'trash:1', '2026-01-03 00:00:00', '2026-01-03 00:00:00')");
        jdbc.update("INSERT INTO physical_files (id, sha256, size, storage_key, created_at) VALUES " +
                "(100, ?, 1024, 'blobs/aa/1', '2026-01-01 00:00:00'), " +
                "(101, ?, 2048, 'blobs/bb/2', '2026-01-01 00:00:00')",
                "a".repeat(64), "b".repeat(64));
        jdbc.update("INSERT INTO files (id, user_id, folder_id, physical_file_id, name, deletion_key, created_at, updated_at) VALUES " +
                "(11, 7, 1, 101, 'a-first.txt', '', '2026-01-04 00:00:00', '2026-01-04 00:00:00'), " +
                "(12, 7, 1, 100, 'b-second.txt', '', '2026-01-05 00:00:00', '2026-01-05 00:00:00'), " +
                "(13, 7, 1, 100, 'deleted.txt', 'trash:2', '2026-01-05 00:00:00', '2026-01-05 00:00:00')");

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            CatalogQueryMapper mapper = session.getMapper(CatalogQueryMapper.class);

            // 第 1 页 (size=3): 2 个活跃文件夹始终排在文件前面（按名称忽略大小写 Alpha-dir -> zeta-dir），接着是 a-first.txt
            List<CatalogQueryMapper.CatalogRow> page1 =
                    mapper.selectFolderContentsPage(7L, 1L, "name", "asc", 3, 0L);
            assertThat(page1).extracting(CatalogQueryMapper.CatalogRow::getName)
                    .containsExactly("Alpha-dir", "zeta-dir", "a-first.txt");
            assertThat(page1.get(0).getType()).isEqualTo("folder");
            assertThat(page1.get(0).getSize()).isNull();
            assertThat(page1.get(2).getType()).isEqualTo("file");
            assertThat(page1.get(2).getSize()).isEqualTo(2048L);

            // 第 2 页 (size=3): 仅剩 b-second.txt
            List<CatalogQueryMapper.CatalogRow> page2 =
                    mapper.selectFolderContentsPage(7L, 1L, "name", "asc", 3, 3L);
            assertThat(page2).extracting(CatalogQueryMapper.CatalogRow::getName)
                    .containsExactly("b-second.txt");
        }
    }

    @Test
    void searchSqlShouldPreventWildcardInjectionAndExcludeRootFolder() {
        jdbc.update("INSERT INTO folders (id, user_id, parent_id, name, deletion_key, created_at, updated_at) VALUES " +
                "(1, 5, NULL, 'root_100%', '', '2026-01-01 00:00:00', '2026-01-01 00:00:00'), " +
                "(2, 5, 1, 'tax_100%_done', '', '2026-01-02 00:00:00', '2026-01-02 00:00:00'), " +
                "(3, 5, 1, 'taxx1000xdone', '', '2026-01-03 00:00:00', '2026-01-03 00:00:00')");
        jdbc.update("INSERT INTO physical_files (id, sha256, size, storage_key, created_at) VALUES " +
                "(200, ?, 512, 'blobs/cc/1', '2026-01-01 00:00:00')", "c".repeat(64));
        jdbc.update("INSERT INTO files (id, user_id, folder_id, physical_file_id, name, deletion_key, created_at, updated_at) VALUES " +
                "(21, 5, 1, 200, 'report_100%.pdf', '', '2026-01-04 00:00:00', '2026-01-04 00:00:00'), " +
                "(22, 5, 1, 200, 'reportX1000.pdf', '', '2026-01-05 00:00:00', '2026-01-05 00:00:00')");

        String pattern = SearchService.toSafeLikeContainsPattern("_100%");

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            CatalogQueryMapper mapper = session.getMapper(CatalogQueryMapper.class);

            // 根目录 (parent_id IS NULL) 与仅靠通配符伪匹配的 'taxx1000xdone' / 'reportX1000.pdf' 均不应命中
            assertThat(mapper.countSearchFolders(5L, pattern)).isEqualTo(1L);
            assertThat(mapper.countSearchFiles(5L, pattern)).isEqualTo(1L);

            List<CatalogQueryMapper.CatalogRow> rows =
                    mapper.selectSearchPage(5L, pattern, "all", "updated_at", "desc", 10, 0L);
            assertThat(rows).extracting(CatalogQueryMapper.CatalogRow::getName)
                    .containsExactly("report_100%.pdf", "tax_100%_done");
        }
    }

    @Test
    void userQuotaAndOutboxLeaseClaimSqlShouldBeAtomic() {
        jdbc.update("INSERT INTO users (id, username, password, create_time, used_quota, quota_limit) VALUES " +
                "(1, 'alice', 'hash', '2026-01-01 00:00:00', 800, 1000)");
        LocalDateTime now = LocalDateTime.of(2026, 6, 1, 12, 0, 0);
        jdbc.update("INSERT INTO outbox_events (id, event_id, event_type, payload, status, retry_count, next_retry_at, created_at, updated_at) " +
                "VALUES (10, 'ev-10', 'DELETE_STORAGE_OBJECT', '{}', 'PENDING', 0, ?, ?, ?)",
                now.minusSeconds(5), now.minusSeconds(5), now.minusSeconds(5));

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            UserMapper userMapper = session.getMapper(UserMapper.class);
            assertThat(userMapper.incrementQuotaIfEnough(1L, 200L)).isEqualTo(1);
            assertThat(userMapper.incrementQuotaIfEnough(1L, 1L)).isEqualTo(0);
            assertThat(userMapper.decrementQuotaSafely(1L, 5000L)).isEqualTo(1);
            Long used = jdbc.queryForObject("SELECT used_quota FROM users WHERE id = 1", Long.class);
            assertThat(used).isZero();

            OutboxEventMapper outboxMapper = session.getMapper(OutboxEventMapper.class);
            LocalDateTime leaseUntil = now.plusSeconds(60);
            assertThat(outboxMapper.claimForDispatch(10L, now, leaseUntil)).isEqualTo(1);
            // 同一窗口内第二个节点并发抢占返回 0
            assertThat(outboxMapper.claimForDispatch(10L, now, leaseUntil)).isEqualTo(0);
            // 租约过期后允许重新抢占恢复（模拟前一个节点宕机）
            LocalDateTime afterLease = leaseUntil.plusSeconds(1);
            assertThat(outboxMapper.claimForDispatch(10L, afterLease, afterLease.plusSeconds(60))).isEqualTo(1);
            assertThat(outboxMapper.selectById(10L).getStatus()).isEqualTo(OutboxEventEntity.STATUS_PENDING);
        }
    }

    @Test
    void fileCompareAndSwapAndPhysicalForUpdateLockSqlShouldPreventLostUpdates() {
        jdbc.update("INSERT INTO physical_files (id, sha256, size, storage_key, created_at) VALUES " +
                "(300, ?, 100, 'blobs/11/v1', '2026-01-01 00:00:00'), " +
                "(301, ?, 200, 'blobs/22/v2', '2026-01-01 00:00:00')",
                "1".repeat(64), "2".repeat(64));
        jdbc.update("INSERT INTO files (id, user_id, folder_id, physical_file_id, name, deletion_key, created_at, updated_at) VALUES " +
                "(50, 9, 1, 300, 'doc.md', '', '2026-01-01 00:00:00', '2026-01-01 00:00:00')");

        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            FileMapper fileMapper = session.getMapper(FileMapper.class);
            PhysicalFileMapper physicalMapper = session.getMapper(PhysicalFileMapper.class);

            assertThat(fileMapper.selectActiveForUpdate(9L, 50L).getPhysicalFileId()).isEqualTo(300L);
            assertThat(physicalMapper.selectByIdForUpdate(300L).getStorageKey()).isEqualTo("blobs/11/v1");
            assertThat(physicalMapper.selectBySha256ForUpdate("2".repeat(64)).getId()).isEqualTo(301L);
            assertThat(fileMapper.findAnyIdByPhysicalFileIdForUpdate(300L)).isEqualTo(50L);

            LocalDateTime t1 = LocalDateTime.of(2026, 6, 1, 12, 1, 0);
            // 第一个写入方携带旧 physical_file_id=300 CAS 成功 (返回 1)
            assertThat(fileMapper.compareAndSwapPhysicalFile(50L, 9L, 300L, 301L, t1)).isEqualTo(1);
            // 第二个并发写入方仍持旧快照 physical_file_id=300 CAS 必然失败 (返回 0)，阻止覆盖！
            assertThat(fileMapper.compareAndSwapPhysicalFile(50L, 9L, 300L, 300L, t1.plusSeconds(1))).isEqualTo(0);
            assertThat(fileMapper.findAnyIdByPhysicalFileIdForUpdate(300L)).isNull();
            assertThat(fileMapper.findAnyIdByPhysicalFileIdForUpdate(301L)).isEqualTo(50L);
        }
    }
}
