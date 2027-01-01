package com.gying.movie.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.mapper.MovieMetadataMapper;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.impl.MonitoringService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MovieControllerReadTest {
    private final IMovieMetadataService movies = mock(IMovieMetadataService.class);
    private final IResourceLinkService resources = mock(IResourceLinkService.class);
    private final MovieMetadataMapper mapper = mock(MovieMetadataMapper.class);
    private final LambdaQueryChainWrapper<MovieMetadata> query = new LambdaQueryChainWrapper<>(mapper);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
    private final MovieController controller = new MovieController();
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MovieMetadata movie = new MovieMetadata();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(controller, "movieService", movies);
        ReflectionTestUtils.setField(controller, "resourceService", resources);
        ReflectionTestUtils.setField(controller, "monitoringService", new MonitoringService(jdbc, redis));
        ReflectionTestUtils.setField(controller, "minioUrlPrefix", "https://images.example.test/movies");
        movie.setId("fixture");
        movie.setPosterUrl("posters/fixture.jpg");
        new MybatisConfiguration().addMapper(MovieMetadataMapper.class);
        when(movies.lambdaQuery()).thenReturn(query);
        when(mapper.selectPage(any(Page.class), any(Wrapper.class))).thenAnswer(invocation -> {
            Page<MovieMetadata> page = invocation.getArgument(0);
            page.setTotal(67);
            page.setRecords(List.of(movie));
            return page;
        });
    }

    @Test
    void searchReturnsItsPageAndPublicPosterWhenRedisFails() {
        when(redis.opsForZSet().incrementScore(anyString(), anyString(), anyDouble()))
                .thenThrow(new RedisConnectionFailureException("fixture cache outage"));

        var result = list(2, 30, "fixture");

        assertEquals(List.of(movie), result.getRecords());
        assertEquals(67, result.getTotal());
        assertEquals(2, result.getCurrent());
        assertEquals("https://images.example.test/movies/posters/fixture.jpg", movie.getPosterUrl());
    }

    @Test
    void searchReturnsItsPageWhenOnlyTheStatisticsInsertFails() {
        when(jdbc.update(anyString(), any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("fixture statistics outage"));

        assertEquals(List.of(movie), list(1, 30, "fixture").getRecords());
    }

    @ParameterizedTest
    @CsvSource({"-2147483648,-2147483648,1,1", "0,0,1,1", "2,30,2,30", "2147483647,2147483647,2147483647,60"})
    void existingPaginationBoundsArePreserved(int page, int size, long expectedPage, long expectedSize) {
        var result = list(page, size, null);
        assertEquals(expectedPage, result.getCurrent());
        assertEquals(expectedSize, result.getSize());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void blankSearchDoesNotWriteStatistics(String keyword) {
        assertEquals(List.of(movie), list(1, 30, keyword).getRecords());
        verifyNoInteractions(jdbc, redis);
    }

    @Test
    void realMovieQueryFailureIsNotSwallowed() {
        var failure = new DataAccessResourceFailureException("fixture movie query outage");
        when(mapper.selectPage(any(Page.class), any(Wrapper.class))).thenThrow(failure);
        assertSame(failure, assertThrows(DataAccessResourceFailureException.class, () -> list(1, 30, "fixture")));
        verifyNoInteractions(jdbc, redis);
    }

    @Test
    void detailReturnsMovieAndResourcesWhenViewRecordingFails() {
        ResourceLink link = new ResourceLink();
        link.setId(1L);
        when(movies.getById("fixture")).thenReturn(movie);
        when(resources.getResourcesByMovieId("fixture")).thenReturn(List.of(link));
        when(jdbc.update(anyString(), any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("fixture statistics outage"));

        var result = controller.getMovieDetail("fixture", request);

        assertSame(movie, result.getMovie());
        assertEquals(List.of(link), result.getResources());
        verifyNoInteractions(redis);
    }

    @Test
    void missingMovieStillReturnsNotFoundWithoutResourceOrTelemetryQueries() {
        var failure = assertThrows(ResponseStatusException.class, () -> controller.getMovieDetail("missing", request));
        assertEquals(404, failure.getStatusCode().value());
        verifyNoInteractions(resources, jdbc, redis);
    }

    @Test
    void oldMovieLinkReturnsCanonicalDetailAndItsResources() {
        ResourceLink link=new ResourceLink(); link.setId(42L);
        when(movies.getById("old-movie-id")).thenReturn(movie);
        when(resources.getResourcesByMovieId("fixture")).thenReturn(List.of(link));
        var result=controller.getMovieDetail("old-movie-id",request);
        assertEquals("fixture",result.getMovie().getId()); assertEquals(List.of(link),result.getResources());
        verify(resources,never()).getResourcesByMovieId("old-movie-id");
    }

    @Test
    void explicitCardViewKeepsTheLegacyFullResponseAndSelectsOnlyCardColumns() {
        movie.setSummary("complete summary");
        var compact = controller.movieList(1, 30, null, null, null, null, null, null, null, "card", request);
        var card = (com.gying.movie.dto.MovieCardDTO) compact.getRecords().get(0);
        assertEquals("fixture", card.id());
        assertNull(card.summary());
        assertFalse(query.getWrapper().getSqlSelect().contains("summary"));
        assertFalse(query.getWrapper().getSqlSelect().contains("actors"));
        var full = controller.movieList(1, 30, null, null, null, null, null, null, null, "full", request);
        assertEquals("complete summary", ((MovieMetadata) full.getRecords().get(0)).getSummary());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> controller.movieList(1, 30, null, null, null, null, null, null, null, "unknown", request)).getStatusCode().value());
    }

    @Test
    void onlyTheUnfilteredFirstCardPageCanReuseAnExistingShelf() {
        var home = mock(com.gying.movie.service.impl.MovieHomeService.class);
        var shelf = new Page<com.gying.movie.dto.MovieCardDTO>(1, 30, 75);
        ReflectionTestUtils.setField(controller, "movieHomeService", home);
        when(home.cachedShelf("tv")).thenReturn(shelf);
        assertSame(shelf, controller.movieList(1, 30, "tv", null, null, null, null, null, "featured", "card", request));
        verifyNoInteractions(movies);
        when(movies.getFeaturedPage(any(), any())).thenReturn(new Page<>());
        controller.movieList(2, 30, "tv", null, null, null, null, null, "featured", "card", request);
        controller.movieList(1, 30, "tv", null, "剧情", null, null, null, "featured", "card", request);
        controller.movieList(1, 30, "tv", null, null, null, null, null, "featured", "full", request);
        controller.movieList(1, 15, "tv", null, null, null, null, null, "featured", "card", request);
        controller.movieList(1, 30, "mv", null, null, null, null, null, "featured", "card", request);
        verify(movies, times(5)).getFeaturedPage(any(), any());
        verify(home, times(1)).cachedShelf("tv");
    }

    @Test
    void seasonsOnlySelectNavigationFieldsAndCannotReplaceTheFullSeriesCache() {
        var index = mock(com.gying.movie.service.impl.CatalogSearchIndexService.class);
        ReflectionTestUtils.setField(controller, "catalogSearchIndexService", index);
        when(index.findSeriesIds("name")).thenReturn(List.of("fixture"));
        when(movies.lambdaQuery()).thenAnswer(call -> new LambdaQueryChainWrapper<>(mapper));
        when(mapper.selectList(any(Wrapper.class))).thenReturn(List.of(movie));
        movie.setSeason(3);
        movie.setTitleEn("Fixture");
        movie.setSummary("Full synopsis");
        var seasons = controller.seriesView("name", "seasons");
        assertEquals(List.of(new MovieController.Season("fixture", 3, null, "Fixture")), seasons);
        assertEquals(seasons, controller.seriesView("name", "seasons"));
        var full = controller.getSeriesList("name");
        assertEquals("Full synopsis", full.get(0).getSummary());
        assertSame(full, controller.seriesView("name", "full"));
        assertSame(full, controller.seriesView("name", "legacy"));
        var arguments = org.mockito.ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper, times(2)).selectList(arguments.capture());
        assertEquals("id,season,title_cn,title_en", arguments.getAllValues().get(0).getSqlSelect());
        assertNull(arguments.getAllValues().get(1).getSqlSelect());
        for (Wrapper<?> selection : arguments.getAllValues()) {
            assertTrue(selection.getSqlSegment().replace(" ", "").endsWith("ORDERBYseasonASC,idASC"));
        }
    }

    @Test
    void seriesUsesIndexShortCircuitAndCachesRepeatedHits() {
        var searchIndex = mock(com.gying.movie.service.impl.CatalogSearchIndexService.class);
        ReflectionTestUtils.setField(controller, "catalogSearchIndexService", searchIndex);
        when(searchIndex.findSeriesIds("不存在的系列")).thenReturn(List.of());
        when(searchIndex.findSeriesIds("绝命毒师")).thenReturn(List.of("fixture"));
        when(mapper.selectList(any(Wrapper.class))).thenReturn(List.of(movie));

        assertTrue(controller.getSeriesList("不存在的系列").isEmpty());
        verify(mapper, never()).selectList(any(Wrapper.class));

        var first = controller.getSeriesList("绝命毒师");
        var second = controller.getSeriesList("绝命毒师");
        assertEquals(List.of(movie), first);
        assertSame(first, second);
        verify(mapper, times(1)).selectList(any(Wrapper.class));
    }

    @Test
    void cardViewCachesMovieCardDtoPageDirectlyAndKeepsFullViewSeparate() {
        var searchIndex = mock(com.gying.movie.service.impl.CatalogSearchIndexService.class);
        ReflectionTestUtils.setField(controller, "catalogSearchIndexService", searchIndex);
        movie.setSummary("complete summary");

        var firstCard = controller.movieList(1, 30, null, null, null, null, null, null, null, "card", request);
        var secondCard = controller.movieList(1, 30, null, null, null, null, null, null, null, "card", request);
        assertSame(firstCard, secondCard);
        assertInstanceOf(com.gying.movie.dto.MovieCardDTO.class, firstCard.getRecords().get(0));
        assertSame(firstCard.getRecords().get(0), secondCard.getRecords().get(0));
        verify(mapper, times(1)).selectPage(any(Page.class), any(Wrapper.class));

        var firstFull = controller.movieList(1, 30, null, null, null, null, null, null, null, "full", request);
        var secondFull = controller.movieList(1, 30, null, null, null, null, null, null, null, "full", request);
        assertSame(firstFull, secondFull);
        assertInstanceOf(MovieMetadata.class, firstFull.getRecords().get(0));
        verify(mapper, times(2)).selectPage(any(Page.class), any(Wrapper.class));

        controller.purgeExpiredCaches();
        assertSame(firstCard, controller.movieList(1, 30, null, null, null, null, null, null, null, "card", request));
    }

    @Test
    void homeAndFiltersSetPublicShortTtlCacheControlHeaders() {
        var homeService = mock(com.gying.movie.service.impl.MovieHomeService.class);
        var homeDto = new com.gying.movie.dto.MovieHomeDTO(new Page<>(), new Page<>(), new Page<>(), new Page<>());
        when(homeService.home()).thenReturn(homeDto);
        ReflectionTestUtils.setField(controller, "movieHomeService", homeService);

        var homeResponse = new MockHttpServletResponse();
        assertSame(homeDto, controller.home(request, homeResponse));
        assertEquals(MovieController.HOME_CACHE_CONTROL, homeResponse.getHeader("Cache-Control"));

        var searchIndex = mock(com.gying.movie.service.impl.CatalogSearchIndexService.class);
        var cachedFilters = java.util.Map.of("genres", List.of("科幻"), "regions", List.of("中国"),
                "languages", List.of("汉语普通话"), "years", List.of("2026"));
        when(searchIndex.filterOptions("mv")).thenReturn(cachedFilters);
        ReflectionTestUtils.setField(controller, "catalogSearchIndexService", searchIndex);

        var filtersResponse = new MockHttpServletResponse();
        assertSame(cachedFilters, controller.getFilterOptions("mv", false, filtersResponse));
        assertEquals(MovieController.FILTERS_CACHE_CONTROL, filtersResponse.getHeader("Cache-Control"));

        var fallbackResponse = new MockHttpServletResponse();
        assertNotNull(controller.getFilterOptions("tv", false, fallbackResponse));
        assertEquals(MovieController.FILTERS_CACHE_CONTROL, fallbackResponse.getHeader("Cache-Control"));
    }

    @Test
    void compactFiltersLimitEachRowWithoutMutatingAllOptions() {
        var index = mock(com.gying.movie.service.impl.CatalogSearchIndexService.class);
        ReflectionTestUtils.setField(controller, "catalogSearchIndexService", index);
        var tags = java.util.stream.IntStream.range(0, 70).mapToObj(i -> "tag-" + i).toList();
        var options = java.util.Map.of("genres", tags, "years", List.of("2999", "2020", "2010"),
                "regions", List.of("United States of America", "美国", "Japan", "大陆", "日本"));
        when(index.filterOptions("mv")).thenReturn(options);
        var compact = controller.getFilterOptions("mv", true, null);
        assertEquals(tags.subList(0, 20), compact.get("genres"));
        assertEquals(List.of("2020", "2010"), compact.get("years"));
        assertEquals(List.of("美国", "大陆", "日本", "United States of America", "Japan"), compact.get("regions"));
        assertSame(options, controller.getFilterOptions("mv", false, null));
    }

    private Page<MovieMetadata> list(int page, int size, String keyword) {
        return controller.getMovieList(page, size, null, keyword, null, null, null, null, null, request);
    }
}
