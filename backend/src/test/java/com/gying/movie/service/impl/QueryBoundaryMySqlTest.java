package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.gying.movie.config.MybatisPlusConfig;
import com.gying.movie.config.QqBotProperties;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.ResourceReport;
import com.gying.movie.mapper.MovieMetadataMapper;
import com.gying.movie.mapper.ResourceLinkMapper;
import com.gying.movie.mapper.ResourceReportMapper;
import com.gying.movie.mapper.UserFavoriteMapper;
import com.gying.movie.mapper.UserNotificationMapper;
import com.gying.movie.security.RedisRateLimiter;
import com.gying.movie.service.IQqBotService;
import com.gying.movie.service.ResourceListFilter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.ibatis.cache.CacheKey;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** Actual mappers and MySQL; only a marked, fresh, network-none container is accepted. */
@EnabledIfEnvironmentVariable(named = "QUERY_BOUNDARY_MYSQL_FIXTURE", matches = "network-none-tmpfs")
class QueryBoundaryMySqlTest {
    private static JdbcTemplate jdbc;
    private static DataSourceTransactionManager transactions;
    private static MovieMetadataServiceImpl movies;
    private static ResourceLinkServiceImpl resources;
    private static ResourceReportServiceImpl reports;
    private static UserNotificationServiceImpl notifications;
    private static UserFavoriteServiceImpl favorites;
    private static UserFavoriteMapper favoriteMapper;
    private static final Statements statements = new Statements();

    @BeforeAll
    static void initializeFreshFixture() throws Exception {
        String runId = System.getenv("QUERY_BOUNDARY_FIXTURE_ID");
        assertNotNull(runId);
        assertTrue(runId.matches("[0-9a-f]{12}"));
        String url = "jdbc:mysql://127.0.0.1:3306/query_boundary_fixture_" + runId;
        assertEquals(url, System.getenv("QUERY_BOUNDARY_MYSQL_URL"));
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "root", "");
        Properties properties = new Properties();
        properties.setProperty("connectTimeout", "3000");
        properties.setProperty("socketTimeout", "15000");
        properties.setProperty("connectionTimeZone", "Asia/Shanghai");
        properties.setProperty("useSSL", "false");
        dataSource.setConnectionProperties(properties);
        jdbc = new JdbcTemplate(dataSource);
        // All checks precede DDL. Never load application.yml, .env or a production data source.
        assertEquals("gying-query-fixture", jdbc.queryForObject("SELECT @@hostname", String.class));
        assertEquals("query_boundary_fixture_" + runId, jdbc.queryForObject("SELECT DATABASE()", String.class));
        assertEquals(List.of("fixture_marker"), jdbc.queryForList("SHOW TABLES", String.class));
        assertEquals(runId, jdbc.queryForObject("SELECT run_id FROM fixture_marker", String.class));
        assertTrue(jdbc.queryForObject("SELECT VERSION()", String.class).startsWith("8.0."));
        try (Connection connection = dataSource.getConnection()) {
            // Reuse the real notification schema/indexes, only after proving this DB is fresh.
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/migration_notifications.sql"));
            jdbc.execute("""
                    CREATE TABLE movie_metadata (
                        id VARCHAR(64) PRIMARY KEY, status VARCHAR(30), title_cn VARCHAR(255), title_en VARCHAR(500),
                        tmdb_id BIGINT, tmdb_type VARCHAR(20), series_name VARCHAR(255), season INT, year INT,
                        runtime VARCHAR(100), directors JSON, actors JSON, genres JSON, regions JSON, languages JSON,
                        release_dates VARCHAR(500), aliases TEXT, category VARCHAR(20), poster_url VARCHAR(500),
                        douban_score DECIMAL(3,1), imdb_score DECIMAL(3,1), tmdb_popularity DECIMAL(12,4),
                        tmdb_vote_average DECIMAL(3,1), rt_score VARCHAR(50), summary TEXT, resource_status VARCHAR(30),
                        tmdb_last_sync_at DATETIME, created_at DATETIME DEFAULT CURRENT_TIMESTAMP, deleted_at DATETIME,
                        updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='仅用于隔离查询边界测试'
                    """);
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/migration_favorites.sql"));
        }
        // Fixture-only resource table: all mapped columns, no application data or foreign references.
        jdbc.execute("""
            CREATE TABLE resource_link (
                id BIGINT PRIMARY KEY AUTO_INCREMENT, movie_id VARCHAR(64), name VARCHAR(200),
                type VARCHAR(32), provider VARCHAR(50), url VARCHAR(1000), url_hash VARCHAR(64),
                code VARCHAR(100), uploader_id BIGINT, audit_status INT, status VARCHAR(32),
                link_status VARCHAR(32), report_count INT, source VARCHAR(50), source_ref VARCHAR(200),
                source_url VARCHAR(1000), auto_collected BOOLEAN, validated_at DATETIME,
                last_check_error VARCHAR(500), remark VARCHAR(1000), quality VARCHAR(100),
                subtitle VARCHAR(100), file_size VARCHAR(100), version_note VARCHAR(200),
                reject_reason VARCHAR(500), created_at DATETIME, updated_at DATETIME, deleted_at DATETIME,
                KEY fixture_movie (movie_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            COMMENT='仅用于隔离查询边界测试'
            """);
        createListFixtures();
        MybatisConfiguration configuration = new MybatisConfiguration();
        // Fixed fixture node IDs avoid hostname/network discovery in the network-none namespace.
        GlobalConfigUtils.getGlobalConfig(configuration)
                .setIdentifierGenerator(new DefaultIdentifierGenerator(0L, 0L));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment("fixture", new SpringManagedTransactionFactory(), dataSource));
        configuration.addInterceptor(statements);
        configuration.addInterceptor(new MybatisPlusConfig().mybatisPlusInterceptor());
        configuration.addMapper(ResourceLinkMapper.class);
        configuration.addMapper(ResourceReportMapper.class);
        configuration.addMapper(UserNotificationMapper.class);
        configuration.addMapper(MovieMetadataMapper.class);
        configuration.addMapper(UserFavoriteMapper.class);
        var factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        var session = new SqlSessionTemplate(factory);
        movies = new MovieMetadataServiceImpl();
        ReflectionTestUtils.setField(movies, "baseMapper", session.getMapper(MovieMetadataMapper.class));
        resources = new ResourceLinkServiceImpl();
        reports = new ResourceReportServiceImpl();
        notifications = new UserNotificationServiceImpl();
        favoriteMapper = session.getMapper(UserFavoriteMapper.class);
        favorites = new UserFavoriteServiceImpl(session.getMapper(MovieMetadataMapper.class));
        ReflectionTestUtils.setField(favorites, "baseMapper", favoriteMapper);
        ReflectionTestUtils.setField(resources, "baseMapper", session.getMapper(ResourceLinkMapper.class));
        ReflectionTestUtils.setField(reports, "baseMapper", session.getMapper(ResourceReportMapper.class));
        ReflectionTestUtils.setField(notifications, "baseMapper", session.getMapper(UserNotificationMapper.class));
        transactions = new DataSourceTransactionManager(dataSource);
    }

    @Test
    void repeatedSavesSerializeAndChangeOnlyPopularityAndTheOwnersSelection() throws Exception {
        jdbc.update("INSERT INTO movie_metadata(id,title_cn,popularity,updated_at) VALUES ('film','标题',17,'2020-01-01')");
        TransactionTemplate tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
        var workers = Executors.newFixedThreadPool(3);
        var start = new CyclicBarrier(3);
        try {
            var saves = List.of(7L, 7L, 8L).stream().map(user -> workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return tx.execute(status -> favorites.setFavorite(user, "film", true));
            })).toList();
            for (var saved : saves) assertTrue(saved.get(20, TimeUnit.SECONDS).favorited());
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(20, TimeUnit.SECONDS));
        }
        assertEquals(19, jdbc.queryForObject("SELECT popularity FROM movie_metadata WHERE id='film'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM movie_metadata WHERE title_cn='标题' AND updated_at='2020-01-01'", Integer.class));
        statements.clear();
        Map<String, Number> state = favoriteMapper.favoriteState(7L, "film");
        assertEquals(List.of("SELECT"), statements.snapshot());
        assertEquals(2, state.get("cnt").longValue());
        assertEquals(1, state.get("owned").longValue());
        assertEquals(0, favoriteMapper.favoriteState(9L, "film").get("owned").longValue());
        var requested = List.of("film", "FILM", "unrelated");
        statements.clear();
        assertEquals(Set.of("film", "FILM"), favoriteMapper.selectedMovieIds(7L, requested));
        assertEquals(List.of("SELECT"), statements.snapshot());
        assertTrue(favoriteMapper.selectedMovieIds(9L, requested).isEmpty());
        assertFalse(tx.execute(status -> favorites.setFavorite(7L, "film", null)).favorited());
        assertEquals(1, tx.execute(status -> favorites.setFavorite(7L, "film", false)).count());
        assertEquals(18, jdbc.queryForObject("SELECT popularity FROM movie_metadata WHERE id='film'", Integer.class));
        assertTrue(favoriteMapper.selectedMovieIds(7L, requested).isEmpty());
        assertEquals(1, favoriteMapper.favoriteState(8L, "film").get("owned").longValue());
    }

    @Test
    void failedPopularityUpdateRollsBackTheFavorite() {
        jdbc.update("INSERT INTO movie_metadata(id,popularity) VALUES ('overflow',2147483647)");
        TransactionTemplate tx = new TransactionTemplate(transactions);
        assertThrows(ArithmeticException.class, () -> tx.execute(status -> favorites.setFavorite(11L, "overflow", true)));
        assertEquals(0, favoriteMapper.favoriteState(11L, "overflow").get("cnt").longValue());
    }

    private static void createListFixtures() {
        jdbc.execute("""
                CREATE TABLE sys_user (id BIGINT PRIMARY KEY, username VARCHAR(100), nickname VARCHAR(50))
                ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE resource_report (
                    id BIGINT PRIMARY KEY, resource_id BIGINT, user_id BIGINT, reason VARCHAR(255),
                    status VARCHAR(20), created_at DATETIME, handled_at DATETIME
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.update("""
                INSERT INTO sys_user VALUES (71,'uploader','甲上传者'),(72,'fallback',?),(73,'reporter','举报昵称')
                """, " \t ");
        jdbc.update("INSERT INTO movie_metadata(id,title_cn,title_en) VALUES ('list-film','远航','Orbit')");
        jdbc.update("""
                INSERT INTO resource_link
                    (id,movie_id,name,type,provider,url,uploader_id,audit_status,status,link_status,created_at,deleted_at)
                VALUES
                    (501,'list-film','版本甲','DISK','QUARK','one',71,1,'ACTIVE','INVALID','2026-01-01',NULL),
                    (502,'list-film','版本乙','DISK','QUARK','two',71,1,'ACTIVE','INVALID','2026-01-01',NULL),
                    (503,'list-film','其他用户','DISK','QUARK','three',72,1,'ACTIVE','INVALID','2026-01-01',NULL),
                    (504,'list-film','已删除','DISK','QUARK','four',71,1,'DELETED','INVALID','2026-01-02','2026-01-03'),
                    (505,'list-missing','孤立资源','DISK','BAIDU','five',999,1,'ACTIVE','NORMAL','2026-01-01',NULL),
                    (506,'list-film','待审核','DISK','BAIDU','six',71,0,'ACTIVE','NORMAL','2026-01-01',NULL)
                """);
        jdbc.update("""
                INSERT INTO resource_report (id,resource_id,user_id,status,created_at) VALUES
                    (601,501,73,'PENDING','2026-01-01'), (602,502,73,'PENDING','2026-01-01'),
                    (603,505,73,'PENDING','2026-01-01'), (604,504,73,'HANDLED','2026-01-01'),
                    (605,999,999,'PENDING','2026-01-02'), (606,998,73,'HANDLED','2026-01-02')
                """);
    }

    @Test
    void resourcePagesFilterAndJoinBeforeLimitingWithoutLeakingOtherOwnersOrDeletedRows() {
        var search = new ResourceListFilter("INVALID", "QUARK", " Orbit ");
        statements.clear();
        var mine = resources.pageWithLabels(0, 0, search.mine(71L, 1, "list-film"));
        assertEquals(List.of("SELECT", "SELECT"), statements.snapshot());
        assertEquals(1, mine.getCurrent());
        assertEquals(1, mine.getSize());
        assertEquals(2, mine.getTotal());
        assertEquals(1, mine.getRecords().size());
        var row = mine.getRecords().get(0);
        assertEquals(502L, row.getId());
        assertEquals("远航", row.getMovieTitle());
        assertEquals("甲上传者", row.getUploaderName());
        assertEquals("two", row.getUrl());
        assertEquals(501L, resources.pageWithLabels(2, 1, search.mine(71L, 1, "list-film")).getRecords().get(0).getId());

        var admin = resources.pageWithLabels(1, 500, search.resources(1, null, "DISK", false));
        assertEquals(100, admin.getSize());
        assertEquals(List.of(503L, 502L, 501L), admin.getRecords().stream().map(ResourceLink::getId).toList());
        assertEquals("fallback", admin.getRecords().get(0).getUploaderName());
        var all = resources.pageWithLabels(1, 20, search.resources(null, null, null, true));
        assertEquals(4, all.getTotal());
        assertEquals(504L, all.getRecords().get(0).getId());
        var missing = resources.pageWithLabels(1, 20, new ResourceListFilter(null, "", "孤立")
                .resources(null, null, null, false)).getRecords().get(0);
        assertNull(missing.getMovieTitle());
        assertNull(missing.getUploaderName());
    }

    @Test
    void reportPagesUseCombinedFiltersAndPreserveOrphanReportsAndHistoricalLabels() {
        for (String keyword : List.of("远航", "uploader", "甲上传者", "reporter", "举报昵称")) {
            var search = new ResourceListFilter("INVALID", "QUARK", keyword);
            statements.clear();
            var first = reports.pageWithLabels(1, 1, search.reports("PENDING"));
            assertEquals(List.of("SELECT", "SELECT"), statements.snapshot());
            assertEquals(2, first.getTotal());
            assertEquals(1, first.getRecords().size());
            var row = first.getRecords().get(0);
            assertEquals(602L, row.getId());
            assertEquals(502L, row.getResourceId());
            assertEquals("版本乙", row.getResourceName());
            assertEquals("远航", row.getMovieTitle());
            assertEquals("甲上传者", row.getUploaderName());
            assertEquals("reporter", row.getReporterName());
            assertEquals("PENDING", row.getStatus());
        }
        var unfiltered = new ResourceListFilter(" ", null, "");
        var pending = reports.pageWithLabels(1, 20, unfiltered.reports("PENDING"));
        assertEquals(List.of(605L, 603L, 602L, 601L), pending.getRecords().stream().map(ResourceReport::getId).toList());
        assertNull(pending.getRecords().get(0).getReporterName());
        assertNull(pending.getRecords().get(0).getResourceName());
        var reviewed = reports.pageWithLabels(1, 20, new ResourceListFilter(null, null, "reporter").reports("HANDLED"));
        assertEquals(2, reviewed.getTotal());
        assertNull(reviewed.getRecords().get(0).getMovieId());
        assertEquals("已删除", reviewed.getRecords().get(1).getResourceName());
        assertEquals(0, reports.pageWithLabels(1, 20, new ResourceListFilter("INVALID", "BAIDU", "")
                .reports(null)).getTotal());
    }

    @Test
    void magnetSearchUsesCorrelatedPublicLinksAndOnlyReturnsTheRequestedSeasonOncePerHash() {
        // The public-link query also excludes expired cloud shares via these three joins.
        jdbc.execute("""
                CREATE TABLE qq_transfer_cleanup_job (
                    provider VARCHAR(50), resource_link_id BIGINT, transfer_task_id BIGINT, status VARCHAR(32), delete_after DATETIME
                ) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE quark_transfer_task (id BIGINT PRIMARY KEY, share_url_hash VARCHAR(64), share_url VARCHAR(1000))
                CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci
                """);
        jdbc.execute("CREATE TABLE xunlei_transfer_task LIKE quark_transfer_task");
        jdbc.update("""
                INSERT INTO movie_metadata(id,title_cn,category,season,year,status) VALUES
                    ('bt-first','星桥','tv',1,2023,'ACTIVE'), ('bt-second','星桥','tv',2,2025,'ACTIVE'),
                    ('bt-hidden','星桥','tv',2,2026,'ACTIVE')
                """);
        String prefix = "magnet:?xt=urn:btih:";
        String current = prefix + "ab".repeat(20) + "&dn=latest";
        String duplicate = prefix + "AB".repeat(20) + "&dn=previous";
        String other = prefix + "cd".repeat(20);
        // Any leaked row on bt-hidden would incorrectly force a same-season movie choice.
        jdbc.update("""
                INSERT INTO resource_link
                    (movie_id,name,type,url,audit_status,status,link_status,source,deleted_at,created_at) VALUES
                    ('bt-first','星桥 第1季','MAGNET',?,1,'ACTIVE','NORMAL',NULL,NULL,'2023-01-01'),
                    ('bt-second','星桥 第2季 4K','MAGNET',?,1,'ACTIVE','NORMAL',NULL,NULL,'2025-02-01'),
                    ('bt-second','星桥 第2季 旧版','MAGNET',?,1,'ACTIVE','NORMAL',NULL,NULL,'2025-01-01'),
                    ('bt-second','星桥 第1季','MAGNET',?,1,'ACTIVE','NORMAL',NULL,NULL,'2025-03-01'),
                    ('bt-second','种子文件','TORRENT',?,1,'ACTIVE','NORMAL',NULL,NULL,NULL),
                    ('bt-hidden','临时','MAGNET',?,1,'ACTIVE','NORMAL','BAIDU_TEMP',NULL,NULL),
                    ('bt-hidden','待审','MAGNET',?,0,'ACTIVE','NORMAL',NULL,NULL,NULL),
                    ('bt-hidden','下架','MAGNET',?,1,'DELETED','NORMAL',NULL,NULL,NULL),
                    ('bt-hidden','已删','MAGNET',?,1,'ACTIVE','NORMAL',NULL,'2026-01-01',NULL),
                    ('bt-hidden','失效','MAGNET',?,1,'ACTIVE','INVALID',NULL,NULL,NULL),
                    ('bt-hidden','种子','TORRENT',?,1,'ACTIVE','NORMAL',NULL,NULL,NULL),
                    ('bt-hidden','归档','MAGNET','https://example.invalid/archive',1,'ACTIVE','NORMAL',NULL,NULL,NULL)
                """, other, current, duplicate, other, other, other, other, other, other, other, other);

        // The exact English title used to fall outside the 30 most popular hits for "the".
        jdbc.batchUpdate("INSERT INTO movie_metadata(id,title_en,popularity,status) VALUES (?,?,999,'ACTIVE')",
                java.util.stream.IntStream.range(0, 30).mapToObj(i -> new Object[]{"rank-" + i, "The Other " + i}).toList());
        jdbc.update("""
                INSERT INTO movie_metadata(id,title_cn,title_en,category,season,year,status) VALUES
                    ('rank-hit','致命魔术','The Prestige','mv',NULL,2006,'ACTIVE'),
                    ('rank-old','沙丘','Dune','mv',NULL,1984,'ACTIVE'),
                    ('rank-new','沙丘','Dune','mv',NULL,2021,'ACTIVE'),
                    ('rank-tv','权力的游戏 第8季',NULL,'tv',8,2019,'ACTIVE')
                """);
        jdbc.update("""
                INSERT INTO resource_link(movie_id,name,type,url,audit_status,status,link_status)
                SELECT id,COALESCE(title_cn,title_en),'MAGNET',?,1,'ACTIVE','NORMAL'
                FROM movie_metadata WHERE id LIKE 'rank-%'
                """, other);
        var search = new QqBotServiceImpl(new QqBotProperties(), null, null, null, null, movies, resources,
                null, null, null, null, null, null, null, null, null, null, null, null,
                org.mockito.Mockito.mock(RedisRateLimiter.class));
        try {
            statements.clear();
            var result = search.searchMagnets("星桥 第2季", "web:fixture");
            assertEquals(List.of("SELECT", "SELECT"), statements.snapshot());
            assertEquals(List.of(new IQqBotService.MagnetLink("星桥 第2季 4K", current)), result.links());
            assertTrue(result.text().contains("2025"));
            var choices = search.searchMagnets("星桥", "web:fixture");
            assertTrue(choices.text().contains("第1季") && choices.text().contains("第2季"));
            assertFalse(choices.text().contains("2026"));
            assertTrue(choices.links().isEmpty());
            var english = search.searchMagnets("The Prestige", "web:fixture");
            assertEquals("致命魔术", english.links().get(0).name());
            var edition = search.searchMagnets("沙丘 2021", "web:fixture");
            assertEquals(1, edition.links().size());
            assertTrue(edition.text().contains("2021"));
            var series = search.searchMagnets("权力的游戏 第八季", "web:fixture");
            assertEquals("权力的游戏 第8季", series.links().get(0).name());
        } finally {
            search.shutdownSearchExecutor();
        }
    }

    @Test
    void actualResourceMapperEnforcesEveryVisibilityConditionAndLiteralMovieId() {
        List<Object[]> rows = new ArrayList<>();
        Map<String, Set<String>> expected = new HashMap<>();
        int sequence = 0;
        for (String movie : List.of("matrix-a", "matrix-b", "matrix-a' OR 1=1 --")) {
            expected.put(movie, new HashSet<>());
            for (Integer audit : Arrays.asList(1, 0, 2, null)) {
                for (String status : Arrays.asList("ACTIVE", "DELETED", null)) {
                    for (boolean deleted : List.of(false, true)) {
                        for (String link : Arrays.asList(null, "NORMAL", "SUSPECT", "INVALID")) {
                            for (String type : List.of("DISK", "TORRENT")) {
                                String name = "matrix-row-" + (++sequence);
                                rows.add(new Object[]{movie, name, audit, status,
                                        deleted ? Timestamp.valueOf("2026-01-01 00:00:00") : null, link, type});
                                if (Integer.valueOf(1).equals(audit) && "ACTIVE".equals(status)
                                        && !deleted && !"INVALID".equals(link)) expected.get(movie).add(name);
                            }
                        }
                    }
                }
            }
        }
        jdbc.batchUpdate("INSERT INTO resource_link(movie_id,name,audit_status,status,deleted_at,link_status,type) VALUES (?,?,?,?,?,?,?)", rows);
        assertEquals(576, rows.size());
        for (var entry : expected.entrySet()) {
            statements.clear();
            List<ResourceLink> found = resources.getResourcesByMovieId(entry.getKey());
            assertEquals(6, found.size());
            assertEquals(entry.getValue(), new HashSet<>(found.stream().map(ResourceLink::getName).toList()));
            assertTrue(found.stream().allMatch(row -> entry.getKey().equals(row.getMovieId())));
            assertEquals(List.of("SELECT"), statements.snapshot());
        }
        assertTrue(resources.getResourcesByMovieId("missing-movie").isEmpty());
    }

    @Test
    void actualUnreadUpdatePreservesOtherUsersNullFlagsAndNonReadColumns() {
        insertNotifications(100, 3, false);
        insertNotifications(100, 2, true);
        insertNotifications(100, 1, null);
        insertNotifications(101, 4, false);
        var before = jdbc.queryForList("SELECT id,user_id,title,content,target_id,created_at FROM user_notification WHERE user_id IN (100,101) ORDER BY id");
        statements.clear();
        assertEquals(3, notifications.markAllRead(100L));
        assertEquals(List.of("UPDATE"), statements.snapshot(), "Exactly one update, without entity reads");
        assertEquals(0, unread(100));
        assertEquals(4, unread(101));
        assertEquals(1, count("user_id=100 AND read_flag IS NULL"));
        assertEquals(before, jdbc.queryForList("SELECT id,user_id,title,content,target_id,created_at FROM user_notification WHERE user_id IN (100,101) ORDER BY id"));
        assertEquals(0, notifications.markAllRead(100L), "Already-read rows must not be counted a second time");
        assertEquals(0, notifications.markAllRead(999999L));
    }

    @Test
    void missingUserCannotBecomeAnUnscopedDatabaseUpdate() {
        statements.clear();
        assertEquals(0, notifications.markAllRead(null));
        assertTrue(statements.snapshot().isEmpty());
    }

    @Test
    void mapperParticipatesInRollbackWithoutLosingTheUnreadRows() {
        insertNotifications(200, 5, false);
        TransactionTemplate transaction = new TransactionTemplate(transactions);
        Integer updated = transaction.execute(status -> {
            int affected = notifications.markAllRead(200L);
            assertEquals(0, unread(200));
            status.setRollbackOnly();
            return affected;
        });
        assertEquals(5, updated);
        assertEquals(5, unread(200));
    }

    @Test
    void concurrentReadAllDoesNotDoubleCountOrTouchAnotherUser() throws Exception {
        insertNotifications(300, 400, false);
        insertNotifications(301, 7, false);
        var executor = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        try {
            statements.clear();
            java.util.concurrent.Callable<Integer> update = () -> {
                start.await(10, TimeUnit.SECONDS);
                return notifications.markAllRead(300L);
            };
            var first = executor.submit(update);
            var second = executor.submit(update);
            var counts = new ArrayList<>(List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)));
            counts.sort(Integer::compareTo);
            assertEquals(List.of(0, 400), counts);
            assertEquals(List.of("UPDATE", "UPDATE"), statements.snapshot());
            assertEquals(0, unread(300));
            assertEquals(7, unread(301));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS));
        }
    }

    @Test
    void databaseWriteFailurePropagatesInsteadOfReturningSuccess() {
        insertNotifications(400, 2, false);
        TransactionTemplate transaction = new TransactionTemplate(transactions);
        statements.clear();
        DataAccessException error = assertThrows(DataAccessException.class, () -> transaction.execute(status -> {
            // Let MySQL, not the driver's Connection.setReadOnly hint, reject the mapper's UPDATE.
            jdbc.execute("SET TRANSACTION READ ONLY");
            return notifications.markAllRead(400L);
        }));
        SQLException sql = assertInstanceOf(SQLException.class, error.getMostSpecificCause());
        assertEquals(1792, sql.getErrorCode());
        assertEquals("25006", sql.getSQLState());
        assertEquals(List.of("UPDATE"), statements.snapshot(), "The real mapper must attempt the rejected write");
        assertEquals(2, unread(400));
    }

    @Test
    void existingUserReadIndexIsAvailableToTheUpdatePlan() {
        insertNotifications(500, 8, false);
        List<Object[]> noise = new ArrayList<>();
        for (long user = 10000; user < 11000; user++) {
            for (int i = 0; i < 5; i++) noise.add(new Object[]{user, false});
        }
        jdbc.batchUpdate("INSERT INTO user_notification(user_id,read_flag,type,title) VALUES (?,?,'COMMENT_REPLY','隔离测试')", noise);
        var plan = jdbc.queryForMap("EXPLAIN UPDATE user_notification SET read_flag=TRUE WHERE user_id=? AND read_flag=FALSE", 500);
        assertEquals("user_notification", plan.get("table"));
        assertNotNull(plan.get("possible_keys"));
        assertTrue(plan.get("possible_keys").toString().contains("idx_user_read_created"));
        assertTrue(Set.of("idx_user_read_created", "idx_user_created").contains(plan.get("key")), "Use an existing user-prefixed index: " + plan);
        assertNotEquals("ALL", plan.get("type"));
        assertEquals(8, notifications.markAllRead(500L));
        assertEquals(5000, count("user_id >= 10000 AND read_flag=FALSE"));
    }

    private static void insertNotifications(long userId, int quantity, Boolean read) {
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < quantity; i++) rows.add(new Object[]{userId, read});
        jdbc.batchUpdate("INSERT INTO user_notification(user_id,read_flag,type,title,content,target_id) VALUES (?,?,'COMMENT_REPLY','隔离测试','fixture-only','fixture-target')", rows);
    }

    private static long unread(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM user_notification WHERE user_id=? AND read_flag=FALSE", Long.class, userId);
    }

    private static long count(String fixtureCondition) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM user_notification WHERE " + fixtureCondition, Long.class);
    }

    @Intercepts({
        @Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}),
        // MyBatis-Plus passes both COUNT and page queries through the six-argument overload.
        @Signature(type = Executor.class, method = "query", args = {MappedStatement.class, Object.class,
                RowBounds.class, ResultHandler.class, CacheKey.class, BoundSql.class})
    })
    static class Statements implements Interceptor {
        private final ConcurrentLinkedQueue<String> commands = new ConcurrentLinkedQueue<>();
        @Override public Object intercept(Invocation invocation) throws Throwable {
            commands.add(((MappedStatement) invocation.getArgs()[0]).getSqlCommandType().name());
            return invocation.proceed();
        }
        void clear() { commands.clear(); }
        List<String> snapshot() { return List.copyOf(commands); }
    }
}
