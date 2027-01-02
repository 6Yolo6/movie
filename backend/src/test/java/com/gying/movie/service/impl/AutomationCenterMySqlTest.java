package com.gying.movie.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.IMovieSourceIdentityService;
import com.gying.movie.utils.ResourceHubHashUtils;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.gying.movie.mapper.*;
import com.gying.movie.service.ISocialPostLogService;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

/** Runs only in the network-isolated, disposable MySQL fixture. */
@EnabledIfEnvironmentVariable(named = "QUERY_BOUNDARY_MYSQL_FIXTURE", matches = "network-none-tmpfs")
class AutomationCenterMySqlTest {
    private static AutomationCenterService center;
    private static ResourceLinkServiceImpl links;
    private static ResourceDiscoveryResultServiceImpl discoveries;
    private static SocialPublishTargetServiceImpl targets;
    private static SocialPostLogServiceImpl logs;
    private static JdbcTemplate fixture;

    @BeforeAll static void isolatedSchema() throws Exception {
        String id = System.getenv("QUERY_BOUNDARY_FIXTURE_ID");
        assertNotNull(id);
        assertTrue(id.matches("[0-9a-f]{12}"));
        String base = "jdbc:mysql://127.0.0.1:3306/";
        String url = base + "query_boundary_fixture_" + id;
        assertEquals(url, System.getenv("QUERY_BOUNDARY_MYSQL_URL"));
        var control = new JdbcTemplate(new DriverManagerDataSource(url, "root", ""));
        assertEquals("gying-query-fixture", control.queryForObject("SELECT @@hostname", String.class));
        assertEquals(id, control.queryForObject("SELECT run_id FROM fixture_marker", String.class));
        String db = "automation_fixture_" + id;
        control.execute("CREATE DATABASE " + db);
        var data = new DriverManagerDataSource(base + db, "root", "");
        var jdbc = new JdbcTemplate(data);
        fixture = jdbc;
        assertEquals(db, jdbc.queryForObject("SELECT DATABASE()", String.class));
        // Only extract table definitions. Do not run seeds or other migration statements.
        createTables(jdbc, "schema.sql", "movie_metadata", "resource_hub_task", "resource_discovery_result",
                "resource_link", "resource_operation_log", "social_publish_target", "social_post_log", "sys_config");
        createTables(jdbc, "migration_qq_automation.sql", "qq_bot_search_log", "qq_channel_post_log");
        jdbc.execute("ALTER TABLE resource_link ADD updated_at DATETIME DEFAULT CURRENT_TIMESTAMP, ADD deleted_at DATETIME");
        jdbc.execute("ALTER TABLE movie_metadata ADD deleted_at DATETIME");
        jdbc.update("INSERT INTO movie_metadata(id,title_cn) VALUES ('m','测试片'), ('other','另一部'), ('gone','测试片旧版')");
        jdbc.update("UPDATE movie_metadata SET deleted_at=NOW() WHERE id='gone'");
        jdbc.update("UPDATE movie_metadata SET aliases='我的别名', title_en='Test Film' WHERE id='m'");
        seed(jdbc);
        var config = new MybatisConfiguration();
        GlobalConfigUtils.getGlobalConfig(config).setIdentifierGenerator(new DefaultIdentifierGenerator(0L, 0L));
        config.setMapUnderscoreToCamelCase(true);
        // Flow refreshes follow writes made through plain JDBC in these rollback-only transactions.
        config.setLocalCacheScope(org.apache.ibatis.session.LocalCacheScope.STATEMENT);
        config.setEnvironment(new Environment("fixture", new SpringManagedTransactionFactory(), data));
        for (Class<?> mapper : List.of(MovieMetadataMapper.class, ResourceHubTaskMapper.class, ResourceDiscoveryResultMapper.class,
                ResourceLinkMapper.class, QqBotSearchLogMapper.class, QqChannelPostLogMapper.class,
                SocialPostLogMapper.class, SocialPublishTargetMapper.class)) config.addMapper(mapper);
        var sql = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        links = bind(new ResourceLinkServiceImpl(), sql.getMapper(ResourceLinkMapper.class));
        targets = bind(new SocialPublishTargetServiceImpl(), sql.getMapper(SocialPublishTargetMapper.class));
        logs = bind(new SocialPostLogServiceImpl(), sql.getMapper(SocialPostLogMapper.class));
        discoveries = bind(new ResourceDiscoveryResultServiceImpl(), sql.getMapper(ResourceDiscoveryResultMapper.class));
        center = new AutomationCenterService(
                bind(new ResourceHubTaskServiceImpl(), sql.getMapper(ResourceHubTaskMapper.class)),
                discoveries,
                links,
                bind(new QqBotSearchLogServiceImpl(), sql.getMapper(QqBotSearchLogMapper.class)),
                bind(new QqChannelPostLogServiceImpl(), sql.getMapper(QqChannelPostLogMapper.class)),
                logs, targets,
                bind(new MovieMetadataServiceImpl(), sql.getMapper(MovieMetadataMapper.class)));
    }

    private static void createTables(JdbcTemplate jdbc, String file, String... names) throws Exception {
        String ddl = new ClassPathResource("db/" + file).getContentAsString(StandardCharsets.UTF_8);
        for (String table : names) {
            var pattern = java.util.regex.Pattern.compile("CREATE TABLE (?:IF NOT EXISTS )?`" + table + "` \\([^;]+;");
            var definition = pattern.matcher(ddl);
            assertTrue(definition.find(), table);
            jdbc.execute(definition.group());
        }
    }

    private static <T> T bind(T service, Object mapper) {
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        return service;
    }

    @Test void tiebaContinuationSurvivesRestartAndCanOnlyBeClaimedOnce() {
        var start = java.time.LocalDateTime.of(2027, 1, 2, 10, 0);
        var first = new TiebaBatchProgress(7, "电影", "10:00", 3, 1, start, start.minusDays(1), 101);
        var second = new TiebaBatchProgress(7, "电影", "10:00", 3, 2, start, start.minusDays(1), 102);
        new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(fixture.getDataSource()))
                .executeWithoutResult(tx -> {
                    tx.setRollbackOnly();
                    first.save(fixture);
                    var restored = TiebaBatchProgress.load(fixture);
                    assertEquals(first, restored);
                    assertTrue(restored.take(fixture));
                    assertFalse(first.take(fixture));
                    assertNull(TiebaBatchProgress.load(fixture));
                    second.save(fixture);
                    first.save(fixture);
                    assertFalse(first.take(fixture));
                    assertEquals(second, TiebaBatchProgress.load(fixture));
                });
    }

    private static void seed(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO resource_hub_task(id,task_type,movie_id,status,updated_at) VALUES "
                + "(1,'DISCOVERY','m',NULL,'2020-01-01'), (2,'DISCOVERY','m','FAILED',NOW())");
        jdbc.update("INSERT INTO resource_discovery_result(id,movie_id,task_id,resource_link_id,source,code,share_url) "
                + "VALUES (3,'m',1,4,'SOURCE','private','https://example.org/item?pwd=private')");
        jdbc.update("INSERT INTO resource_link(id,movie_id,url,link_status,deleted_at) VALUES "
                + "(4,'m','https://example.org/item','INVALID',NULL), (5,'m','https://example.org/hidden','NORMAL',NOW())");
        jdbc.update("INSERT INTO qq_bot_search_log(movie_id,status,reply_preview) VALUES ('m','SUCCEEDED','private')");
        jdbc.update("INSERT INTO qq_channel_post_log(movie_id,resource_link_id,status) VALUES ('m',4,'POSTED')");
        jdbc.update("INSERT INTO social_publish_target(id,platform,account_key,name) VALUES (6,'WEIBO','private','test')");
        jdbc.update("INSERT INTO social_post_log(id,movie_id,target_id,resource_link_id,platform,status) VALUES "
                + "(7,'m',6,4,'WEIBO','PREPARE_FAILED'), (8,'m',6,5,'WEIBO','UNKNOWN')");
        jdbc.update("INSERT INTO qq_bot_search_log(movie_id,status) WITH RECURSIVE n(i) AS "
                + "(SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<105) SELECT 'other','SUCCEEDED' FROM n");
    }

    @Test void literalMovieLookupIncludesAliasesAndNeverInventsAnIdentity() {
        for (String query : List.of("m", "测试", "测试片", "我的别名", "Test Film")) {
            assertThat(center.searchMovies(query)).extracting(AutomationCenterService.MovieOption::movieId)
                    .containsExactly("m");
        }
        for (String query : List.of("%", "_", "gone", "虚构片名", "   ")) {
            assertThat(center.searchMovies(query)).isEmpty();
        }
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> center.flow("gone"));
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> center.flow("虚构片名"));
    }

    @Test void dailyPublishingPrioritizesVerifiedGyingUpdatesThenFallsBackToNewestMovie() {
        var jdbc = fixture;
        var since = java.time.LocalDateTime.now().minusDays(1);
        jdbc.update("INSERT INTO movie_metadata(id,title_cn,updated_at) VALUES ('daily-a','A',NOW()-INTERVAL 3 DAY),('daily-b','B',NOW())");
        jdbc.update("""
            INSERT INTO resource_link(id,movie_id,url,provider,source,type,status,link_status,audit_status,auto_collected,validated_at,source_ref) VALUES
            (101,'daily-a','https://pan.quark.cn/s/ABC','QUARK','RESOURCE_HUB','DISK','ACTIVE','NORMAL',1,1,NOW(),NULL),
            (102,'daily-b','https://pan.baidu.com/s/XYZ','BAIDU','GYING_PUBLISHED','DISK','ACTIVE','NORMAL',1,1,NOW(),'ref')
            """);
        java.util.function.Function<Long,Long> pick = target -> jdbc.queryForObject(SocialPublishingService.DAILY_SQL,
                (rs, n) -> rs.getLong("resource_link_id"), target, since);
        assertEquals(102L, pick.apply(7L));
        jdbc.update("INSERT INTO resource_operation_log(movie_id,resource_link_id,operation_type,status) VALUES ('daily-a',101,'GYING_PUBLISH','SUCCESS')");
        assertEquals(101L, pick.apply(7L));
        jdbc.update("INSERT INTO social_post_log(target_id,movie_id,resource_link_id,platform,status) VALUES (7,'daily-a',101,'WEIBO','UNKNOWN')");
        assertEquals(102L, pick.apply(7L));
        assertEquals(101L, pick.apply(8L));
        var choices = jdbc.queryForList(SocialPublishingService.TIEBA_DAILY_SQL, 8L, since);
        assertThat(choices).extracting(row -> ((Number) row.get("resource_link_id")).longValue()).containsExactly(101L, 102L);
        assertEquals(ResourceHubHashUtils.sha256("https://pan.quark.cn/s/ABC"), choices.get(0).get("url_hash"));
        assertThat(jdbc.queryForList(SocialPublishingService.TIEBA_NEXT_SQL, 8L)).hasSize(1);
    }

    @Test void manualLinksAreTrustedDirectlyAndTheirDiscoveriesNeverEnterTheWorker() {
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(fixture.getDataSource());
        new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(status -> {
            status.setRollbackOnly();
            String movie = "local";
            String origin = "https://pan.quark.cn/s/Orig";
            fixture.update("INSERT INTO movie_metadata(id,title_cn,status) VALUES ('local','样片','ACTIVE')");
            fixture.update("""
                INSERT INTO resource_link(id,movie_id,url,provider,source,audit_status,report_count) VALUES
                (821,'local',?,'QUARK','ADMIN_MANUAL',1,0),
                (822,'local','https://pan.quark.cn/s/pending','QUARK','ADMIN_MANUAL',0,0),
                (823,'local','https://pan.quark.cn/s/reported','QUARK','ADMIN_MANUAL',1,1),
                (824,'local','https://example.org/s/rejected','QUARK','ADMIN_MANUAL',1,0),
                (825,'local','https://pan.quark.cn/s/invalid','QUARK','ADMIN_MANUAL',1,0),
                (826,'local','https://pan.quark.cn/s/probe','QUARK','ADMIN_MANUAL',1,0),
                (827,'local','https://pan.quark.cn/s/review','QUARK','USER',1,0)
                """, origin);
            fixture.update("UPDATE resource_link SET auto_collected=1 WHERE id=821");
            fixture.update("UPDATE resource_link SET link_status='INVALID' WHERE id=825");
            fixture.update("UPDATE resource_link SET last_check_error='prior' WHERE id=826");
            assertEquals(821L, links.getOne(new QueryWrapper<ResourceLink>().eq("movie_id", movie)
                    .exists(SocialPublishingService.SELECTABLE_LINK)).getId());
            assertEquals(2, links.count(new QueryWrapper<ResourceLink>().eq("movie_id", movie)
                    .exists(SocialPublishingService.RECHECKABLE_LINK)));
            assertEquals(1, links.count(ResourceDiscoveryServiceImpl.savedSelection(movie, "a", origin + "?pwd=demo#sub")));
            assertEquals(1, links.count(ResourceDiscoveryServiceImpl.existingShareByUrl(movie, origin + "#sub")));
            assertEquals(0, links.count(ResourceDiscoveryServiceImpl.existingShareByUrl(movie, origin.toLowerCase())));
            // A check error or report blocks sending, but does not make this an external share to transfer again.
            for (String path : List.of("probe", "reported", "invalid", "pending")) {
                String source = "http://pan.quark.cn/s/" + path + "/?pwd=demo#sub";
                assertEquals(1, links.count(ResourceDiscoveryServiceImpl.savedSelection(movie, "a", source)
                        .eq("source", "ADMIN_MANUAL")));
            }
            assertEquals(0, links.count(ResourceDiscoveryServiceImpl.savedSelection("other", "a", origin)));
            assertEquals(0, links.count(ResourceDiscoveryServiceImpl.savedSelection(movie, "a", "https://pan.quark.cn/s/review")));
            fixture.update("""
                INSERT INTO resource_hub_task(id,movie_id,task_type,source,payload) VALUES
                (831,'local','RESOURCE_DISCOVERY','ADMIN_MANUAL', NULL),
                (832,'local','RESOURCE_DISCOVERY','GYING', JSON_OBJECT('deferTransfer',TRUE)),
                (833,'local','RESOURCE_DISCOVERY','AUTO', JSON_OBJECT('deferTransfer',FALSE)),
                (834,'local','RESOURCE_DISCOVERY','PANSOU', NULL)
                """);
            fixture.update("""
                INSERT INTO resource_discovery_result(id,movie_id,source,task_id) VALUES
                (841,'local','ADMIN_MANUAL',831),(842,'local','GYING',832),(843,'local','GYING',833),(844,'local','PANSOU',834)
                """);
            assertThat(discoveries.list(ResourceDiscoveryServiceImpl.automaticDiscoveries().eq("movie_id", movie)))
                    .extracting("id").containsExactlyInAnyOrder(843L, 844L);
            assertEquals(List.of(843L, 844L), fixture.queryForList("""
                SELECT discovery_result_id FROM (SELECT id AS discovery_result_id FROM resource_discovery_result
                WHERE movie_id = 'local') transfer WHERE NOT EXISTS (
                """ + ResourceHubWorkerServiceImpl.SELECTED_TRANSFER + ") ORDER BY discovery_result_id", Long.class));
            // Write through the same MyBatis session as the preceding count so its query cache is invalidated.
            var owned = new com.gying.movie.entity.ResourceLink();
            owned.setMovieId(movie);
            owned.setUrl("https://pan.quark.cn/s/own");
            owned.setProvider("QUARK");
            owned.setSource("RESOURCE_HUB");
            owned.setSourceUrl(origin);
            owned.setAuditStatus(1);
            owned.setAutoCollected(true);
            owned.setValidatedAt(java.time.LocalDateTime.now());
            assertTrue(links.save(owned));
            assertEquals(2, links.count(ResourceDiscoveryServiceImpl.savedSelection(movie, "a", origin)));
            assertEquals(0, links.count(ResourceDiscoveryServiceImpl.savedSelection(movie, "b", origin.toLowerCase())));
        });
    }

    @Test void discardOnlyTheConfirmedUnsubmittedDraftAndPreserveMovieHistory() {
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(fixture.getDataSource());
        new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(status -> {
            status.setRollbackOnly();
            var publisher = new SocialPublishingService(targets, logs, null, fixture);
            var identities = org.mockito.Mockito.mock(IMovieSourceIdentityService.class);
            var actions = new AutomationActionService(null, links, targets, logs, null, identities,
                    new ResourceHubProperties(), null, publisher, fixture);
            try {
                verifyTiebaQueue(fixture, actions, publisher);
            } finally {
                actions.stopSyncs();
                publisher.shutdown();
            }
        });
    }

    private void verifyTiebaQueue(JdbcTemplate jdbc, AutomationActionService actions, SocialPublishingService publisher) {
        jdbc.update("INSERT INTO movie_metadata(id,title_cn) VALUES ('draft','原片'),('manual','手工片')");
        jdbc.update("""
            INSERT INTO resource_link(id,movie_id,url,provider,source,audit_status,auto_collected,validated_at) VALUES
            (801,'draft','https://pan.quark.cn/s/Draft','QUARK','RESOURCE_HUB',1,1,NOW()),
            (802,'manual','https://pan.quark.cn/s/Manual','QUARK','ADMIN_MANUAL',1,0,NULL)
            """);
        jdbc.update("INSERT INTO social_publish_target(id,platform,account_key,name,target_ref) VALUES (803,'TIEBA','default','电影吧','电影')");
        jdbc.update("INSERT INTO social_publish_target(id,platform,account_key,name) VALUES (805,'WEIBO','selected','测试微博')");
        jdbc.update("UPDATE resource_link SET created_at=NOW()+INTERVAL 1 MINUTE WHERE id=802");
        String error = "[DAILY_SYNC] Failed before publication: 贴吧草稿核对失败，尚未提交帖子";
        jdbc.update("""
            INSERT INTO social_post_log(id,movie_id,title,target_id,resource_link_id,platform,status,error_message,updated_at)
            VALUES (804,'draft','原片',803,801,'TIEBA','PREPARE_FAILED',?,'2020-01-02 03:04:05')
            """, error);
        var options = actions.options("manual");
        var weibo = options.stream().filter(choice -> "WEIBO".equals(choice.platform()) && choice.targetId() == 805L)
                .findFirst().orElseThrow();
        assertEquals("SEND_OWNED", weibo.kind());
        assertEquals(802L, weibo.resourceId());
        var preview = (Map<?, ?>) publisher.previewOwnedWeibo(805L).get("candidate");
        assertEquals(802L, ((Number) preview.get("resource_link_id")).longValue());
        assertEquals("ADMIN_MANUAL", preview.get("source"));
        var blocked = options.stream().filter(choice -> "TIEBA".equals(choice.platform())).findFirst().orElseThrow();
        assertEquals("QUEUE_BUSY", blocked.reason());
        assertNull(blocked.shareReason());
        var item = blocked.queue();
        assertTrue(item.discardable());
        assertEquals("draft", item.movieId());
        var request = new SocialPublishingService.DiscardTiebaDraft(803L, "draft", 801L, "电影", item.version(), true);

        // Simulate a publisher winning the claim after the read but before the conditional UPDATE.
        var stale = org.mockito.Mockito.mock(ISocialPostLogService.class);
        org.mockito.Mockito.when(stale.getById(804L)).thenReturn(logs.getById(804L));
        var concurrent = new SocialPublishingService(targets, stale, null, jdbc);
        try {
            jdbc.update("UPDATE social_post_log SET status='PREPARING',updated_at=updated_at WHERE id=804");
            assertEquals(409, assertThrows(ResponseStatusException.class,
                    () -> concurrent.discardTiebaDraft(804L, request)).getStatusCode().value());
            assertEquals("PREPARING", jdbc.queryForObject("SELECT status FROM social_post_log WHERE id=804", String.class));
        } finally {
            concurrent.shutdown();
        }
        jdbc.update("UPDATE social_post_log SET status='PREPARE_FAILED',updated_at=updated_at WHERE id=804");
        assertEquals(Map.of("status", "FAILED", "logId", 804L), publisher.discardTiebaDraft(804L, request));
        var row = jdbc.queryForMap("SELECT * FROM social_post_log WHERE id=804");
        assertEquals("FAILED", row.get("status"));
        assertNull(row.get("posted_at"));
        assertNull(row.get("external_url"));
        assertThat((String) row.get("error_message")).startsWith("[TIEBA_NOT_POSTED] ")
                .contains("管理员放弃", "2020-01-02 03:04:05", error);
        assertThat(center.detail("SOCIAL_POST", 804L)).containsEntry("retryEligible", false)
                .containsEntry("retryBlockedReason", "TIEBA_DRAFT_DISCARDED");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM social_post_log WHERE target_id=803 AND status IN ('PENDING','PREPARE_FAILED','PREPARING','PUBLISHING')", Integer.class));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> publisher.discardTiebaDraft(804L, request)).getStatusCode().value());
        var manual = actions.options("manual").stream().filter(choice -> "TIEBA".equals(choice.platform())).findFirst().orElseThrow();
        assertEquals("SEND", manual.kind());
        assertEquals(802L, manual.resourceId());
        assertThat(jdbc.queryForList(SocialPublishingService.TIEBA_DAILY_SQL, 803L, java.time.LocalDateTime.now()))
                .noneMatch(candidate -> List.of("draft", "manual").contains(candidate.get("movie_id")));
    }

    @Test void gyingDigestOnlyUsesVerifiedEventsWithAnIndependentDurableClaimPerGroup() {
        // The daily candidate test scans every eligible movie in this shared fixture.
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(fixture.getDataSource());
        new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(status -> {
            status.setRollbackOnly();
            verifyGyingDigest(fixture);
        });
    }

    private void verifyGyingDigest(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO movie_metadata(id,title_cn) VALUES ('digest','群测试片')");
        jdbc.update("""
            INSERT INTO resource_link(id,movie_id,url,provider,source,type,status,link_status,audit_status,auto_collected,validated_at,source_ref) VALUES
            (210,'digest','https://pan.quark.cn/s/digest','QUARK','RESOURCE_HUB','DISK','ACTIVE','NORMAL',1,1,NOW(),NULL),
            (211,'digest','https://pan.baidu.com/s/digest','BAIDU','GYING_PUBLISHED','DISK','ACTIVE','NORMAL',1,1,NOW(),'r')
            """);
        jdbc.update("""
            INSERT INTO resource_operation_log(movie_id,resource_link_id,operation_type,provider,status,created_at) VALUES
            ('digest',210,'GYING_SYNC','QUARK','SUCCESS',NOW()),
            ('digest',210,'GYING_PUBLISH','QUARK','FAILED',NOW()),
            ('digest',210,'GYING_PUBLISH','QUARK','SUCCESS',NOW()-INTERVAL 25 HOUR),
            ('other',210,'GYING_PUBLISH','QUARK','SUCCESS',NOW()),
            ('digest',210,'GYING_PUBLISH','BAIDU','SUCCESS',NOW())
            """);
        var config = org.mockito.Mockito.mock(com.gying.movie.service.ISysConfigService.class);
        var qq = org.mockito.Mockito.mock(com.gying.movie.client.QqOfficialBotClient.class);
        org.mockito.Mockito.when(config.getConfigValue(QqGyingPushService.GROUPS, "")).thenReturn("11,11,12");
        org.mockito.Mockito.when(qq.groupReady(org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);
        var push = new QqGyingPushService(jdbc, config, qq);
        assertEquals("", push.preview().groups().get(0).text());
        jdbc.update("""
            INSERT INTO resource_operation_log(movie_id,resource_link_id,operation_type,provider,status) VALUES
            ('digest',210,'GYING_PUBLISH','QUARK','SUCCESS'), ('digest',210,'GYING_PUBLISH','QUARK','SUCCESS'),
            ('digest',211,'GYING_PUBLISH','BAIDU','SUCCESS')
            """);
        jdbc.update("UPDATE resource_link SET report_count=1 WHERE id=211");
        var preview = push.preview();
        assertFalse(preview.enabled());
        assertEquals(2, preview.groups().size());
        assertThat(preview.groups().get(0).text()).contains("群测试片").doesNotContain("https", "百度");
        push.runDue();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sys_config", Integer.class));
        org.mockito.Mockito.when(config.getConfigValue(QqGyingPushService.ENABLED, "false")).thenReturn("true");
        org.mockito.Mockito.when(qq.groupReady(12L)).thenReturn(false);
        push.runDue();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sys_config", Integer.class));
        org.mockito.Mockito.when(qq.groupReady(12L)).thenReturn(true);
        org.mockito.Mockito.when(qq.sendGroupDigest(org.mockito.ArgumentMatchers.eq(11L), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(true);
        push.runDue();
        var restarted = new QqGyingPushService(jdbc, config, qq);
        restarted.runDue();
        var sent = restarted.preview().groups();
        assertEquals("ACCEPTED", sent.get(0).lastStatus());
        assertEquals("UNKNOWN", sent.get(1).lastStatus());
        assertEquals("", sent.get(0).text());
        org.mockito.Mockito.verify(qq, org.mockito.Mockito.times(2)).sendGroupDigest(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.contains("https://pan.quark.cn/s/digest"));
        jdbc.update("INSERT INTO resource_operation_log(movie_id,resource_link_id,operation_type,provider,status) VALUES ('digest',210,'GYING_PUBLISH','QUARK','SUCCESS')");
        restarted.runDue();
        org.mockito.Mockito.verify(qq, org.mockito.Mockito.times(4)).sendGroupDigest(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test void sharedPublicationMatchesHistoricalBindingsCaseSensitiveIdsAndUrlVariants() {
        var link = new com.gying.movie.entity.ResourceLink();
        link.setMovieId("scope"); link.setId(411L); link.setSource("GYING_PUBLISHED");
        link.setSourceRef("MixedId"); link.setUrl("https://example.org/s/AbC?pwd=fixture");
        var insert = "INSERT INTO resource_link (id,movie_id,url,source,source_ref) VALUES (?,?,?,?,?)";
        try {
            fixture.update(insert, 411, "scope", link.getUrl(), "GYING_PUBLISHED", "MixedId");
            fixture.update(insert, 412, "other", "https://example.org/s/abc", "GYING_PUBLISHED", "mixedid");
            assertFalse(GyingPublicationScope.shared(links, link));
            fixture.update("UPDATE resource_link SET source_ref='MixedId' WHERE id=412");
            assertTrue(GyingPublicationScope.shared(links, link));
            fixture.update("UPDATE resource_link SET source_ref='other',url='https://example.org/s/AbC/#dir',deleted_at=NOW() WHERE id=412");
            assertTrue(GyingPublicationScope.shared(links, link));
            fixture.update("UPDATE resource_link SET source='RESOURCE_BINDING',source_ref='411',url='changed' WHERE id=412");
            assertTrue(GyingPublicationScope.shared(links, link));
            fixture.update("UPDATE resource_link SET source='USER' WHERE id=412");
            assertFalse(GyingPublicationScope.shared(links, link));
        } finally {
            fixture.update("DELETE FROM resource_link WHERE id IN (411,412)");
        }
    }

    @Test void movieFlowIsBoundedPerSourceAndExcludesOtherMoviesAndDeletedLinks() {
        var flow = center.flow(" m ");
        assertThat(flow).containsEntry("movieId", "m").containsEntry("title", "测试片").containsEntry("truncated", false);
        assertThat((List<?>) flow.get("events")).hasSize(8);
        assertThat(flow.toString()).contains("RESOURCE_DISCOVERY", "SOCIAL_POST", "QQ_CHANNEL_POST")
                .doesNotContain("private", "hidden", "movieId=other");
        assertThat(center.flow("other")).containsEntry("truncated", true);
        assertThat((List<?>) center.flow("other").get("events")).hasSize(30);
        assertThrows(IllegalArgumentException.class, () -> center.flow(" "));
    }

    @Test void countsAndFiltersUseTheSameVisibleRows() {
        var overview = center.overview(100, null, null);
        assertThat(overview.get("domains")).isEqualTo(Map.of("RESOURCE_HUB_TASK", 2L, "RESOURCE_DISCOVERY", 1L,
                "RESOURCE_LINK", 1L, "QQ_BOT_SEARCH", 106L, "QQ_CHANNEL_POST", 1L, "SOCIAL_POST", 2L));
        assertThat(((Map<?, ?>) overview.get("statuses")).get("RESOURCE_LINK")).isEqualTo(Map.of("INVALID", 1L));
        assertThat((List<?>) overview.get("events")).hasSize(100);
        assertThat(center.events(1, "RESOURCE_HUB_TASK", "unknown").get(0)).containsEntry("taskId", 1L);
        assertThrows(IllegalArgumentException.class, () -> center.detail("RESOURCE_LINK", 5L));
    }

    @Test void discoveryMatchesOnlyItsTaskAndLinkAndAppliesTargetPolicy() {
        var detail = center.detail("RESOURCE_DISCOVERY", 3L);
        assertThat((List<?>) detail.get("timeline")).hasSize(6);
        assertThat(detail.toString()).contains("https://example.org/item", "retryEligible=true", "QQ_BOT_SEARCH")
                .doesNotContain("private", "taskId=2", "resourceLinkId=5");
        assertThat(center.detail("SOCIAL_POST", 8L)).containsEntry("retryEligible", false);
    }

    @Test void oldAnchorSurvivesTruncation() {
        var detail = center.detail("QQ_BOT_SEARCH", 2L);
        assertThat(detail).containsEntry("truncated", true);
        var timeline = (List<?>) detail.get("timeline");
        assertThat(timeline).hasSize(100);
        assertEquals(detail.get("record"), timeline.get(0));
        assertEquals(106L, ((Map<?,?>) timeline.get(99)).get("recordId"));
    }
}
