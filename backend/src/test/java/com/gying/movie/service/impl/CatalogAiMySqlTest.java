package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.controller.CatalogAiController;
import com.gying.movie.dto.AuthUser;
import com.gying.movie.security.RedisRateLimiter;
import com.gying.movie.utils.AuthHelper;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="QUERY_BOUNDARY_MYSQL_FIXTURE",matches="network-none-tmpfs")
class CatalogAiMySqlTest {
    private static JdbcTemplate jdbc;
    private static CatalogAiService catalog;
    private static final ObjectMapper mapper=new ObjectMapper();
    @BeforeAll static void freshMarkedFixtureOnly() {
        String id=System.getenv("QUERY_BOUNDARY_FIXTURE_ID");assertNotNull(id);assertTrue(id.matches("[0-9a-f]{12}"));
        String url="jdbc:mysql://127.0.0.1:3306/query_boundary_fixture_"+id;
        assertEquals(url,System.getenv("QUERY_BOUNDARY_MYSQL_URL"));
        var ds=new DriverManagerDataSource(url,"root","");
        var props=new Properties();props.setProperty("connectTimeout","3000");props.setProperty("socketTimeout","15000");props.setProperty("connectionTimeZone","Asia/Shanghai");ds.setConnectionProperties(props);
        jdbc=new JdbcTemplate(ds);
        assertEquals("gying-query-fixture",jdbc.queryForObject("SELECT @@hostname",String.class));
        assertEquals(List.of("fixture_marker"),jdbc.queryForList("SHOW TABLES",String.class));
        assertEquals(id,jdbc.queryForObject("SELECT run_id FROM fixture_marker",String.class));
        jdbc.execute("CREATE TABLE movie_metadata(id VARCHAR(64) PRIMARY KEY,title_cn VARCHAR(255),title_en VARCHAR(255),aliases JSON,series_name VARCHAR(255),year INT,release_dates VARCHAR(255),season INT,category VARCHAR(8),tmdb_type VARCHAR(20),poster_url VARCHAR(255),genres JSON,directors JSON,actors JSON,summary TEXT,regions JSON,languages JSON,runtime VARCHAR(100),douban_score DOUBLE,imdb_score DOUBLE,tmdb_vote_average DOUBLE,tmdb_popularity DOUBLE,popularity INT,status VARCHAR(20),deleted_at DATETIME,created_at DATETIME DEFAULT CURRENT_TIMESTAMP,updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP) CHARACTER SET utf8mb4");
        jdbc.execute("CREATE TABLE resource_link(id BIGINT PRIMARY KEY,movie_id VARCHAR(64),type VARCHAR(32),source VARCHAR(40),url VARCHAR(255),status VARCHAR(20),audit_status INT,deleted_at DATETIME,link_status VARCHAR(20),updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TABLE user_favorite(user_id BIGINT,movie_id VARCHAR(64),created_at DATETIME DEFAULT CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TABLE resource_operation_log(id BIGINT AUTO_INCREMENT PRIMARY KEY,user_id BIGINT,movie_id VARCHAR(64),operation_type VARCHAR(20),status VARCHAR(20) DEFAULT 'SUCCESS',created_at DATETIME DEFAULT CURRENT_TIMESTAMP)");
        for(int n=1;n<=45;n++)jdbc.update("INSERT INTO movie_metadata(id,title_cn,title_en,year,category,genres,directors,actors,douban_score,tmdb_popularity,status) VALUES(?,?,?,2020,'mv','[\"科幻\"]','[]','[]',8,20,'ACTIVE')","spider_"+n,"蜘蛛侠"+n,"Spider-Man "+n);
        jdbc.update("INSERT INTO movie_metadata(id,title_cn,category,genres,douban_score,status) VALUES('romance','爱情片','mv','[\"爱情\"]',9,'ACTIVE'),('gone','蜘蛛侠删除','mv','[]',9,'ACTIVE'),('inactive','蜘蛛侠停用','mv','[]',9,'INACTIVE'),('alias','小蜘蛛','tv','[\"科幻\"]',8,'ACTIVE'),('wild','片名%_','mv','[]',8,'ACTIVE')");
        jdbc.update("UPDATE movie_metadata SET deleted_at=NOW() WHERE id='gone'");jdbc.update("UPDATE movie_metadata SET aliases='[\"蜘蛛侠\"]' WHERE id='alias'");
        jdbc.update("INSERT INTO resource_link(id,movie_id,status,audit_status,deleted_at,link_status) VALUES(1,'spider_1','ACTIVE',1,NULL,'NORMAL'),(2,'spider_1','ACTIVE',0,NULL,'NORMAL'),(3,'spider_1','ACTIVE',1,NULL,'INVALID')");
        jdbc.update("INSERT INTO user_favorite(user_id,movie_id) VALUES(1,'spider_1'),(2,'romance')");
        jdbc.update("UPDATE movie_metadata SET summary='宇航员穿越时空寻找人类新的家园',runtime='118分钟',regions='[\"美国\"]',languages='[\"英语\"]' WHERE id='spider_1'");
        jdbc.update("UPDATE movie_metadata SET summary='时间循环中的机器人',runtime='100分钟',year=2024 WHERE id='spider_2'");
        catalog=new CatalogAiService(jdbc,mapper);
    }
    @AfterAll static void removeOnlyThisTestClassTables() {
        if(jdbc==null)return;
        String id=System.getenv("QUERY_BOUNDARY_FIXTURE_ID");
        assertEquals("gying-query-fixture",jdbc.queryForObject("SELECT @@hostname",String.class));
        assertEquals("query_boundary_fixture_"+id,jdbc.queryForObject("SELECT DATABASE()",String.class));
        assertEquals(id,jdbc.queryForObject("SELECT run_id FROM fixture_marker",String.class));
        // Only this marked network-none fixture owns these tables; leave its marker intact.
        for(String table:List.of("resource_operation_log","user_favorite","resource_link","movie_metadata"))jdbc.execute("DROP TABLE "+table);
    }
    @Test void completeSearchHasNoThreeRowLimitAndPagesDoNotOverlap() {
        var first=catalog.search("蜘蛛侠",1,20);var last=catalog.search("蜘蛛侠",3,20);
        assertEquals(46,first.path("catalog").path("total").asInt());assertEquals(20,first.path("evidence").get(0).path("movies").size());
        assertEquals(6,last.path("evidence").get(0).path("movies").size());
        Set<String> ids=new HashSet<>();for(int page=1;page<=3;page++)catalog.search("蜘蛛侠",page,20).path("evidence").get(0).path("movies").forEach(m->assertTrue(ids.add(m.path("id").asText())));
        assertEquals(46,ids.size());assertFalse(ids.contains("gone"));assertFalse(ids.contains("inactive"));
    }
    @Test void wildcardIsLiteralAndResourceCountRequiresReviewedNormalRows() {
        assertEquals(1,catalog.search("%_",1,20).path("catalog").path("total").asInt());
        var films=catalog.search("蜘蛛侠1",1,30).path("evidence").get(0).path("movies");
        assertEquals(1,films.get(0).path("resourceCount").asInt());
    }
    @Test void profilesRemainPerUserAndColdStartIsExplicit() {
        var a=catalog.recommendations(1L,CatalogRecommendationEngine.Constraints.none(),12);
        var b=catalog.recommendations(2L,CatalogRecommendationEngine.Constraints.none(),12);
        var c=catalog.recommendations(999L,CatalogRecommendationEngine.Constraints.none(),12);
        assertTrue(a.path("catalog").path("personalized").asBoolean());assertFalse(c.path("catalog").path("personalized").asBoolean());
        assertTrue(a.path("evidence").get(0).path("movies").get(0).path("genres").toString().contains("科幻"));
        assertNotEquals(a.path("evidence").get(0).path("movies"),b.path("evidence").get(0).path("movies"));
        assertFalse(a.toString().contains("user_id"));assertFalse(a.toString().contains("collaborative"));
    }
    @Test void authenticatedViewsDeduplicateAndDoNotRecordUnknownOrInactiveMovies() {
        var auth=mock(AuthHelper.class);when(auth.requireUser("owner")).thenReturn(new AuthUser(77L,"fixture","USER"));
        var controller=new CatalogAiController(auth,catalog,jdbc,mock(RedisRateLimiter.class));
        var body=mapper.createObjectNode().put("movieId","spider_3");
        assertEquals(true,controller.view("owner",body).get("recorded"));assertEquals(false,controller.view("owner",body).get("recorded"));
        assertEquals(false,controller.view("owner",mapper.createObjectNode().put("movieId","inactive")).get("recorded"));
        assertEquals(false,controller.view("owner",mapper.createObjectNode().put("movieId","missing")).get("recorded"));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM resource_operation_log WHERE user_id=77",Integer.class));
        assertTrue(catalog.recommendations(77L,CatalogRecommendationEngine.Constraints.none(),12).path("catalog").path("personalized").asBoolean());
    }
    @Test void relatedTitlesArePublicRelevantAndExcludeSelfDeletedAndInactive() {
        var service = new CatalogAiService(jdbc, mapper);
        var controller = new com.gying.movie.controller.MovieRecommendationController(service);
        var related = controller.recommendations("spider_1", 8);
        assertEquals(8, related.size());
        assertTrue(related.stream().allMatch(m -> m.path("category").asText().equals("mv") && m.path("genres").toString().contains("科幻")));
        assertTrue(related.stream().noneMatch(m -> Set.of("spider_1", "alias", "gone", "inactive", "romance").contains(m.path("id").asText())));
        assertEquals(12, controller.recommendations("spider_1", 100).size());
        assertTrue(controller.recommendations("romance", 8).isEmpty());
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> controller.recommendations("gone", 8)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> controller.recommendations("../bad", 8)).getStatusCode().value());
    }
    @Test void authenticationAndRequestValidationPrecedeRecording() {
        var auth=mock(AuthHelper.class);when(auth.requireUser(null)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED));
        when(auth.requireUser("owner")).thenReturn(new AuthUser(78L,"fixture","USER"));
        var controller=new CatalogAiController(auth,catalog,jdbc,mock(RedisRateLimiter.class));
        assertThrows(ResponseStatusException.class,()->controller.search(null,"蜘蛛侠",1,20));
        assertThrows(ResponseStatusException.class,()->controller.recommendations(null));
        assertThrows(ResponseStatusException.class,()->controller.view(null,mapper.createObjectNode().put("movieId","spider_1")));
        assertThrows(ResponseStatusException.class,()->controller.view("owner",mapper.createObjectNode().put("movieId","spider_1").put("userId",1)));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM resource_operation_log WHERE user_id=78",Integer.class));
    }

    @Test void plotSearchUsesRealSummaryAndStablePages() {
        var result=catalog.naturalSearch("找关于太空的科幻电影，不超过两小时",1,20);
        assertEquals("natural_search",result.path("catalog").path("kind").asText());
        assertEquals(1,result.path("catalog").path("total").asInt());
        var movie=result.path("evidence").get(0).path("movies").get(0);
        assertEquals("spider_1",movie.path("id").asText());assertTrue(movie.path("summary").asText().contains("宇航员"));
        assertFalse(movie.path("reasons").isEmpty());
        var first=catalog.naturalSearch("找高分科幻电影",1,7);
        Set<String> ids=new HashSet<>();int pages=first.path("catalog").path("pages").asInt();
        for(int n=1;n<=pages;n++)catalog.naturalSearch("找高分科幻电影",n,7).path("evidence").get(0).path("movies").forEach(m->assertTrue(ids.add(m.path("id").asText())));
        assertEquals(first.path("catalog").path("total").asInt(),ids.size());
    }
    @Test void recentMindBendingScenarioAndNoAnswerStayGrounded() {
        var result=catalog.answer(1L,mapper.createObjectNode().put("message","找近几年偏烧脑、时长不超过两小时的科幻电影"));
        assertNull(result);
        var research=new CatalogResearchService(jdbc,mapper);
        var body=mapper.createObjectNode();body.putObject("plan").put("intent","search").put("semanticText","时间循环").put("yearFrom",2022).put("maxRuntime",120).put("category","mv").putArray("genresAll").add("科幻");
        assertEquals("spider_2",research.query(body,mapper.createObjectNode()).path("movies").get(0).path("id").asText());
        assertEquals(0,catalog.naturalSearch("找关于量子海豚火山的电影",1,20).path("catalog").path("total").asInt());
        var auth=mock(AuthHelper.class);when(auth.requireUser(null)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED));
        assertThrows(ResponseStatusException.class,()->new CatalogAiController(auth,catalog,jdbc,mock(RedisRateLimiter.class)).naturalSearch(null,"",1,20));
    }
    @Test void realSqlActorAndShortGenreQueriesReturnFilmsWithMissingResourceStatus() {
        jdbc.update("INSERT INTO movie_metadata(id,title_cn,category,genres,actors,douban_score,status) VALUES('actor_case','演员专用样本','mv','[\"悬疑\"]','[\"小罗伯特·唐尼\"]',8.8,'ACTIVE')");
        var service=new CatalogAiService(jdbc,mapper);
        for(String query:List.of("想看几部高分悬疑片","小罗伯特唐尼演的片"))assertNull(service.answer(999L,mapper.createObjectNode().put("message",query)));
        var body=mapper.createObjectNode();body.putObject("plan").put("intent","search").putArray("actors").add("小罗伯特唐尼");
        var result=new CatalogResearchService(jdbc,mapper).query(body,mapper.createObjectNode());
        assertEquals("actor_case",result.path("movies").get(0).path("id").asText());assertEquals(0,result.path("movies").get(0).path("resourceCount").asInt());
    }
    @Test void researchDocumentsExposeOnlyActivePublicMetadataWithStableFingerprint() {
        var docs=new CatalogResearchService(jdbc,mapper).documents(1,100).path("documents");
        docs.forEach(d->{assertNotEquals("gone",d.path("id").asText());assertNotEquals("inactive",d.path("id").asText());assertEquals(CatalogResearchService.fingerprint(d.path("embeddingText").asText()),d.path("fingerprint").asText());});
        assertFalse(docs.toString().contains("user_id"));
    }
    @Test void researchYearRuntimeAndLanguageFiltersExecuteAgainstRealSqlRows() {
        var body=mapper.createObjectNode();var p=body.putObject("plan").put("intent","search").put("maxRuntime",120);p.putArray("languagesAny").add("English");p.putArray("regionsAny").add("United States of America");
        var result=new CatalogResearchService(jdbc,mapper).query(body,mapper.createObjectNode());assertEquals(1,result.path("movies").size());assertEquals("spider_1",result.path("movies").get(0).path("id").asText());assertEquals(118,result.path("movies").get(0).path("runtimeMinutes").asInt());assertEquals(1,result.path("movies").get(0).path("resourceCount").asInt());
    }
    @Test void researchIdentityProjectionUsesRealNullableTypeAndPreservesConflictingSummary(){
        jdbc.update("INSERT INTO movie_metadata(id,title_cn,year,category,tmdb_type,season,summary,status) VALUES('identity_unknown','未知身份样本',2026,'mv',NULL,2,'钢琴家演奏自己的曲目。','ACTIVE'),('identity_movie','来源电影样本',2026,'mv','movie',1,'一家人寻找失踪的亲人。','ACTIVE'),('identity_conflict','身份冲突样本',2026,'mv','movie',1,'电视特辑节目，歌手现场演唱。','ACTIVE')");
        var research=new CatalogResearchService(jdbc,mapper);var exported=research.documents(1,100).path("documents");
        var rows=new HashMap<String,com.fasterxml.jackson.databind.JsonNode>();exported.forEach(d->rows.put(d.path("id").asText(),d));
        assertEquals(2,rows.get("identity_unknown").path("season").asInt());assertEquals(1,rows.get("identity_movie").path("season").asInt());
        assertFalse(rows.get("identity_unknown").has("tmdbType"));assertEquals("uncertain",rows.get("identity_unknown").path("mediaIdentity").path("status").asText());
        assertEquals("movie",rows.get("identity_movie").path("tmdbType").asText());assertEquals("supported",rows.get("identity_movie").path("mediaIdentity").path("status").asText());
        assertEquals("conflict",rows.get("identity_conflict").path("mediaIdentity").path("status").asText());
        var body=mapper.createObjectNode();body.putObject("plan").put("intent","search").put("category","mv").put("yearFrom",2026).put("limit",20);
        var found=new HashSet<String>();research.query(body,mapper.createObjectNode()).path("movies").forEach(d->found.add(d.path("id").asText()));
        assertTrue(found.contains("identity_movie"));assertTrue(found.contains("identity_unknown"));assertFalse(found.contains("identity_conflict"));
    }

    @Test void sharedSnapshotPreservesRealSqlDocumentsAndNaturalRetrieval() {
        var shared = new CatalogSnapshotService(jdbc, mapper);
        var research = new CatalogResearchService(jdbc, mapper);
        var ai = new CatalogAiService(jdbc, mapper);
        var search = new CatalogSearchIndexService(jdbc, mapper);
        for (Object service : List.of(research, ai, search)) org.springframework.test.util.ReflectionTestUtils.setField(service, "sharedCatalog", shared);
        var legacy = new CatalogResearchService(jdbc, mapper).documents(1, 100).path("documents");
        assertEquals(legacy, research.documents(1, 100).path("documents"));
        var oldNatural = new CatalogAiService(jdbc, mapper).naturalSearch("找关于时间循环的科幻电影", 1, 20);
        var newNatural = ai.naturalSearch("找关于时间循环的科幻电影", 1, 20);
        assertEquals(oldNatural.path("evidence").get(0).path("movies"), newNatural.path("evidence").get(0).path("movies"));
        for (Long user : List.of(1L, 2L, 999L)) {
            assertEquals(new CatalogAiService(jdbc, mapper).recommendations(user, CatalogRecommendationEngine.Constraints.none(), 12)
                    .path("evidence").get(0).path("movies"),
                    ai.recommendations(user, CatalogRecommendationEngine.Constraints.none(), 12).path("evidence").get(0).path("movies"));
        }
        assertEquals(new CatalogSearchIndexService(jdbc, mapper).findMatchingIds("蜘蛛侠"), search.findMatchingIds("蜘蛛侠"));
        assertEquals(new CatalogSearchIndexService(jdbc, mapper).filterOptions("mv"), search.filterOptions("mv"));
    }

    @Test void sharedViewsPreserveMissingScoresAndMixedJsonArraySemantics() {
        jdbc.update("INSERT INTO movie_metadata(id,title_cn,title_en,category,genres,directors,actors,regions,languages,summary,status) VALUES"
                + "('snapshot_nullable','空评分科幻',NULL,'mv','[\"科幻\",42]','[]','[17,\"演员甲\"]','null','[\"中文\"]','太空航行中的一家人。','ACTIVE')");
        try {
            var shared = new CatalogSnapshotService(jdbc, mapper);
            var research = new CatalogResearchService(jdbc, mapper);
            var ai = new CatalogAiService(jdbc, mapper);
            var search = new CatalogSearchIndexService(jdbc, mapper);
            for (Object service : List.of(research, ai, search)) org.springframework.test.util.ReflectionTestUtils.setField(service, "sharedCatalog", shared);
            var legacyResearch = new CatalogResearchService(jdbc, mapper);
            assertEquals(legacyResearch.documents(1, 100).path("documents"), research.documents(1, 100).path("documents"));
            var body = mapper.createObjectNode();
            body.putObject("plan").put("intent", "search").put("semanticText", "太空").put("limit", 20);
            var oldResearch = legacyResearch.query(body, mapper.createObjectNode());
            var newResearch = research.query(body, mapper.createObjectNode());
            oldResearch.remove("queriedAt"); newResearch.remove("queriedAt");
            assertEquals(oldResearch, newResearch);
            var sharedNatural = ai.naturalSearch("太空", 1, 20);
            assertFalse(sharedNatural.path("evidence").get(0).path("movies").isMissingNode());
            assertEquals(new CatalogSearchIndexService(jdbc, mapper).filterOptions("mv"), search.filterOptions("mv"));
            assertTrue(search.filterOptions("mv").get("genres").contains("42"));
            var source = shared.current();
            var aiMovie = source.filmById().get("snapshot_nullable");
            var researchMovie = source.researchFilmById().get("snapshot_nullable");
            assertEquals(0, aiMovie.rating());
            assertEquals(-1, researchMovie.rating());
            assertNull(aiMovie.titleEn());
            assertEquals("", researchMovie.titleEn());
            assertEquals(List.of("科幻", "42"), aiMovie.genres());
            assertEquals(List.of("科幻"), researchMovie.genres());
        } finally {
            jdbc.update("DELETE FROM movie_metadata WHERE id='snapshot_nullable'");
        }
    }

    @Test void sharedRefreshSeesExternalWritesWithoutTimestampOrCountChanges() {
        jdbc.update("INSERT INTO movie_metadata(id,title_cn,category,genres,summary,status,updated_at) VALUES"
                + "('snapshot_refresh','刷新样本','mv','[\"科幻\"]','原始简介','ACTIVE','2000-01-01')");
        jdbc.update("INSERT INTO resource_link(id,movie_id,status,audit_status,link_status,updated_at) VALUES"
                + "(99010,'snapshot_refresh','ACTIVE',1,'NORMAL','2000-01-01')");
        try {
            var ticker = new java.util.concurrent.atomic.AtomicLong(1L);
            var shared = new CatalogSnapshotService(jdbc, mapper, ticker::get);
            var initial = shared.current();
            assertEquals(1, initial.filmById().get("snapshot_refresh").resources());
            jdbc.update("UPDATE movie_metadata SET summary='外部同秒修改',aliases='[\"旧标题别名\"]',updated_at='2000-01-01' WHERE id='snapshot_refresh'");
            ticker.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
            var changed = shared.current();
            assertNotSame(initial, changed);
            assertEquals("原始简介", initial.filmById().get("snapshot_refresh").summary());
            assertEquals("外部同秒修改", changed.filmById().get("snapshot_refresh").summary());
            assertEquals(List.of("snapshot_refresh"), shared.findMatchingIds("旧标题别名"));
            jdbc.update("UPDATE resource_link SET audit_status=0,updated_at='2000-01-01' WHERE id=99010");
            ticker.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
            assertEquals(0, shared.current().filmById().get("snapshot_refresh").resources());
            jdbc.update("UPDATE resource_link SET audit_status=1,link_status='INVALID',updated_at='2000-01-01' WHERE id=99010");
            ticker.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
            assertEquals(0, shared.current().filmById().get("snapshot_refresh").resources());
            jdbc.update("UPDATE movie_metadata SET status='INACTIVE',updated_at='2000-01-01' WHERE id='snapshot_refresh'");
            ticker.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
            assertFalse(shared.current().filmById().containsKey("snapshot_refresh"));
            jdbc.update("UPDATE movie_metadata SET status='ACTIVE',deleted_at=NOW(),updated_at='2000-01-01' WHERE id='snapshot_refresh'");
            ticker.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
            assertFalse(shared.current().filmById().containsKey("snapshot_refresh"));
        } finally {
            jdbc.update("DELETE FROM resource_link WHERE id=99010");
            jdbc.update("DELETE FROM movie_metadata WHERE id='snapshot_refresh'");
        }
    }

    @Test void sharedViewsPreserveNonArrayAndNullItemsWithoutBreakingResearch() {
        jdbc.update("INSERT INTO movie_metadata(id,title_cn,category,genres,directors,actors,summary,status) VALUES"
                + "('snapshot_bad_json','JSON边界样本','mv','null','{}','[\"演员乙\",null]','太空航行。','ACTIVE')");
        try {
            var shared = new CatalogSnapshotService(jdbc, mapper);
            var research = new CatalogResearchService(jdbc, mapper);
            var ai = new CatalogAiService(jdbc, mapper);
            var search = new CatalogSearchIndexService(jdbc, mapper);
            for (Object service : List.of(research, ai, search)) org.springframework.test.util.ReflectionTestUtils.setField(service, "sharedCatalog", shared);
            var legacy = new CatalogResearchService(jdbc, mapper);
            assertEquals(legacy.documents(1, 100).path("documents"), research.documents(1, 100).path("documents"));
            var body = mapper.createObjectNode();
            body.putObject("plan").put("intent", "search").put("semanticText", "太空").put("limit", 20);
            var oldResult = legacy.query(body, mapper.createObjectNode());
            var newResult = research.query(body, mapper.createObjectNode());
            oldResult.remove("queriedAt"); newResult.remove("queriedAt");
            assertEquals(oldResult, newResult);
            assertEquals(new CatalogSearchIndexService(jdbc, mapper).filterOptions("mv"), search.filterOptions("mv"));
            assertEquals(List.of(), shared.current().filmById().get("snapshot_bad_json").genres());
            assertEquals(List.of("演员乙"), shared.current().researchFilmById().get("snapshot_bad_json").actors());
            var sharedNatural = ai.naturalSearch("太空", 1, 20);
            Set<String> resultIds = new HashSet<>();
            sharedNatural.path("evidence").get(0).path("movies").forEach(movie -> resultIds.add(movie.path("id").asText()));
            assertTrue(resultIds.contains("snapshot_bad_json"));
        } finally {
            jdbc.update("DELETE FROM movie_metadata WHERE id='snapshot_bad_json'");
        }
    }

    private org.apache.ibatis.session.SqlSessionFactory catalogFactory() {
        var configuration = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils.getGlobalConfig(configuration)
                .setIdentifierGenerator(new com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator(1L, 1L));
        configuration.setEnvironment(new org.apache.ibatis.mapping.Environment("fixture", new org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory(), jdbc.getDataSource()));
        configuration.setMapUnderscoreToCamelCase(true);
        var pagination = new com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor();
        pagination.addInnerInterceptor(new com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor(com.baomidou.mybatisplus.annotation.DbType.MYSQL));
        configuration.addInterceptor(pagination);
        configuration.addMapper(com.gying.movie.mapper.MovieMetadataMapper.class);
        return new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(configuration);
    }

    @Test void categoryOrdersApplyBeforePaginationAndIgnoreHiddenResources() {
        try (var session = catalogFactory().openSession()) {
            jdbc.update("""
                    INSERT INTO movie_metadata(id,category,status,year,release_dates,popularity,tmdb_popularity,
                      douban_score,imdb_score,created_at,updated_at) VALUES
                    ('rank_a','ac','ACTIVE',2023,'2023-02-03(日本)',10,2,8,6,'2020-01-01','2020-01-01'),
                    ('rank_b','ac','ACTIVE',2023,'2023-12(网络)',0,30,6,9,'2020-01-01','2020-01-01'),
                    ('rank_c','ac','ACTIVE',2023,NULL,20,1,9,8,'2020-01-01','2020-01-01'),
                    ('rank_d','ac','ACTIVE',2022,NULL,99,99,10,10,'2025-01-01','2025-01-01')
                    """);
            jdbc.update("""
                    INSERT INTO resource_link(id,movie_id,type,status,audit_status,link_status,source,url,updated_at) VALUES
                    (99101,'rank_b','DISK','ACTIVE',1,NULL,NULL,NULL,'2021-01-01'),
                    (99102,'rank_c','MAGNET','ACTIVE',1,'NORMAL',NULL,NULL,'2022-01-01'),
                    (99103,'rank_a','DISK','ACTIVE',0,'NORMAL',NULL,NULL,'2025-01-01'),
                    (99104,'rank_a','DISK','ACTIVE',1,'INVALID',NULL,NULL,'2025-01-01'),
                    (99105,'rank_a','MAGNET','ACTIVE',1,'NORMAL','BAIDU_TEMP',NULL,'2025-01-01'),
                    (99106,'rank_a','MAGNET','ACTIVE',1,'NORMAL',NULL,'https://example.test/dbt/abc','2025-01-01')
                    """);
            var movies = session.getMapper(com.gying.movie.mapper.MovieMetadataMapper.class);
            var service = new MovieMetadataServiceImpl();
            var controller = new com.gying.movie.controller.MovieController();
            org.springframework.test.util.ReflectionTestUtils.setField(service, "baseMapper", movies);
            org.springframework.test.util.ReflectionTestUtils.setField(service, "movieMetadataMapper", movies);
            org.springframework.test.util.ReflectionTestUtils.setField(controller, "movieService", service);
            for (var sort : Map.of("updated", "cba", "disk", "bac", "magnet", "cab", "release", "bac",
                    "popular", "bca", "rating", "cab", "imdb", "bca", "time", "abc", "unknown", "abc").entrySet()) {
                StringBuilder ids = new StringBuilder();
                for (int page = 1; page <= 2; page++) {
                    var result = controller.movieList(page, 2, "ac", null, null, null, null, 2023,
                            sort.getKey(), "card", null);
                    assertEquals(3, result.getTotal(), sort.getKey());
                    for (Object card : result.getRecords()) ids.append(((com.gying.movie.dto.MovieCardDTO) card).id().substring(5));
                }
                assertEquals(sort.getValue(), ids.toString(), sort.getKey());
            }
            var options = new CatalogSearchIndexService(jdbc, mapper).filterOptions("mv");
            assertEquals("科幻", options.get("genres").get(0));
        } finally {
            jdbc.update("DELETE FROM resource_link WHERE id BETWEEN 99101 AND 99106");
            jdbc.update("DELETE FROM movie_metadata WHERE id IN ('rank_a','rank_b','rank_c','rank_d')");
        }
    }

    @Test void featuredAndHomeSqlPreserveLegacyRanksCountsAndNullableResourceRules() {
        List<Map<String,Object>> dates = jdbc.queryForList("SELECT id,created_at,updated_at FROM movie_metadata ORDER BY id");
        int sequence = 0;
        for (var row : dates) jdbc.update("UPDATE movie_metadata SET created_at=DATE_ADD('2020-01-01',INTERVAL ? SECOND) WHERE id=?", ++sequence, row.get("id"));
        try {
            jdbc.update("INSERT INTO movie_metadata(id,title_cn,category,genres,popularity,status,updated_at,created_at) VALUES"
                    + "('feature_fixture_old','旧高热','mv','[]',1000,'ACTIVE','2020-01-01','2020-01-01'),"
                    + "('feature_fixture_pending','待审核更新','mv','[]',2,'ACTIVE','2020-01-01','2020-01-02'),"
                    + "('feature_fixture_null','未知更新','mv','[]',3,'ACTIVE','2020-01-01','2020-01-03'),"
                    + "('feature_fixture_deleted','已删资源','mv','[]',4,'ACTIVE','2020-01-01','2020-01-04')");
            jdbc.update("INSERT INTO resource_link(id,movie_id,status,audit_status,link_status,deleted_at) VALUES"
                    + "(99001,'feature_fixture_old','ACTIVE',1,'INVALID',NULL),"
                    + "(99002,'feature_fixture_pending','ACTIVE',0,'NORMAL',NULL),"
                    + "(99003,'feature_fixture_null','ACTIVE',1,NULL,NULL),"
                    + "(99004,'feature_fixture_deleted','ACTIVE',1,'NORMAL',NOW())");
            jdbc.update("INSERT INTO movie_metadata(id,title_cn,category,popularity,status,updated_at,created_at) VALUES"
                    + "('feature_tie_a','并列排序甲','mv',2000000000,'ACTIVE',DATE_SUB(NOW(),INTERVAL 1 DAY),DATE_SUB(NOW(),INTERVAL 2 DAY)),"
                    + "('feature_tie_b','并列排序乙','mv',2000000000,'ACTIVE',DATE_SUB(NOW(),INTERVAL 1 DAY),DATE_SUB(NOW(),INTERVAL 2 DAY))");
            try (var session = catalogFactory().openSession()) {
                var movies = session.getMapper(com.gying.movie.mapper.MovieMetadataMapper.class);
                var query = com.baomidou.mybatisplus.core.toolkit.Wrappers.lambdaQuery(com.gying.movie.entity.MovieMetadata.class)
                        .eq(com.gying.movie.entity.MovieMetadata::getStatus, "ACTIVE").like(com.gying.movie.entity.MovieMetadata::getId, "feature_fixture_")
                        .last("ORDER BY " + com.gying.movie.mapper.MovieMetadataMapper.FEATURED_ORDER);
                var first = movies.selectFeaturedPage(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 2), query);
                var second = movies.selectFeaturedPage(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(2, 2), query);
                List<String> actual = new ArrayList<>(); first.getRecords().forEach(movie -> actual.add(movie.getId())); second.getRecords().forEach(movie -> actual.add(movie.getId()));
                assertEquals(legacyRanks("AND id LIKE 'feature_fixture_%'", 4), actual);
                assertEquals(4, first.getTotal());
                var home = new MovieHomeService(movies, mapper, "/media/").home();
                assertEquals(legacyRanks("AND category='mv'", 30), home.mv().getRecords().stream().map(card -> card.id()).toList());
                assertEquals(legacyRanks("AND category='tv'", 30), home.tv().getRecords().stream().map(card -> card.id()).toList());
                assertEquals(legacyRanks("AND category='ac'", 30), home.ac().getRecords().stream().map(card -> card.id()).toList());
                assertEquals(legacyRanks("", 8), home.recentHot().getRecords().stream().map(card -> card.id()).toList());
                assertEquals(jdbc.queryForObject("SELECT COUNT(*) FROM movie_metadata WHERE status='ACTIVE' AND category='mv'", Long.class), home.mv().getTotal());
                assertEquals(List.of("feature_tie_a", "feature_tie_b"), home.recentHot().getRecords().stream()
                        .map(card -> card.id()).filter(id -> id.startsWith("feature_tie_")).toList());
                for (var card : home.recentHot().getRecords()) assertEquals(jdbc.queryForObject("SELECT summary FROM movie_metadata WHERE id=?", String.class, card.id()), card.summary());
                for (var card : home.mv().getRecords()) assertNull(card.summary());
            }
        } finally {
            jdbc.update("DELETE FROM resource_link WHERE id IN (99001,99002,99003,99004)");
            jdbc.update("DELETE FROM movie_metadata WHERE id LIKE 'feature_fixture_%'");
            jdbc.update("DELETE FROM movie_metadata WHERE id IN ('feature_tie_a','feature_tie_b')");
            for (var row : dates) jdbc.update("UPDATE movie_metadata SET created_at=?,updated_at=? WHERE id=?", row.get("created_at"), row.get("updated_at"), row.get("id"));
        }
    }

    private List<String> legacyRanks(String predicate, int limit) {
        String latest = "COALESCE((SELECT MAX(rl.updated_at) FROM resource_link rl WHERE rl.movie_id=movie_metadata.id "
                + "AND rl.status='ACTIVE' AND rl.deleted_at IS NULL AND COALESCE(rl.link_status,'NORMAL')<>'INVALID'),updated_at,created_at)";
        return jdbc.queryForList("SELECT id FROM movie_metadata WHERE status='ACTIVE' " + predicate
                + " ORDER BY CASE WHEN " + latest + ">=DATE_SUB(NOW(),INTERVAL 30 DAY) THEN 0 ELSE 1 END,"
                + "COALESCE(popularity,0) DESC,COALESCE(tmdb_popularity,0) DESC,"
                + "GREATEST(COALESCE(douban_score,0),COALESCE(imdb_score,0),COALESCE(tmdb_vote_average,0)) DESC,"
                + latest + " DESC,created_at DESC,id ASC LIMIT ?", String.class, limit);
    }
}
