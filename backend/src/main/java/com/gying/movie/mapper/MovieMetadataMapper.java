package com.gying.movie.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.gying.movie.entity.MovieMetadata;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.ResultMap;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import java.util.List;
import java.util.Map;

@Mapper
public interface MovieMetadataMapper extends BaseMapper<MovieMetadata> {
    List<SFunction<MovieMetadata, ?>> CARD_COLUMNS = List.of(
            MovieMetadata::getId, MovieMetadata::getTitleCn, MovieMetadata::getTitleEn,
            MovieMetadata::getCategory, MovieMetadata::getPosterUrl, MovieMetadata::getYear,
            MovieMetadata::getRegions, MovieMetadata::getGenres, MovieMetadata::getPopularity,
            MovieMetadata::getTmdbPopularity, MovieMetadata::getDoubanScore, MovieMetadata::getImdbScore,
            MovieMetadata::getTmdbVoteAverage);

    // The first date may be followed by a market label or more dates. Partial dates sort at the start of the period.
    String RELEASE_ORDER = "CASE WHEN release_dates REGEXP '^[0-9]{4}-[0-9]{2}-[0-9]{2}' THEN LEFT(release_dates,10) "
            + "WHEN release_dates REGEXP '^[0-9]{4}-[0-9]{2}' THEN CONCAT(LEFT(release_dates,7),'-00') "
            + "WHEN release_dates REGEXP '^[0-9]{4}' THEN CONCAT(LEFT(release_dates,4),'-00-00') "
            + "ELSE CONCAT(year,'-00-00') END DESC";
    String FEATURED_ORDER = "CASE WHEN COALESCE(resource_latest.resource_updated_at, updated_at, created_at) "
            + ">= DATE_SUB(NOW(), INTERVAL 30 DAY) THEN 0 ELSE 1 END, "
            + "COALESCE(popularity, 0) DESC, COALESCE(tmdb_popularity, 0) DESC, "
            + "GREATEST(COALESCE(douban_score, 0), COALESCE(imdb_score, 0), COALESCE(tmdb_vote_average, 0)) DESC, "
            + "COALESCE(resource_latest.resource_updated_at, updated_at, created_at) DESC, created_at DESC, movie_metadata.id ASC";
    String RESOURCE_LATEST_JOIN = " LEFT JOIN (SELECT /*+ INDEX(resource_link idx_resource_link_active_movie_cover) */ "
            + "movie_id,MAX(updated_at) resource_updated_at "
            + "FROM resource_link WHERE status='ACTIVE' AND deleted_at IS NULL "
            + "AND COALESCE(link_status,'NORMAL') <> 'INVALID' GROUP BY movie_id) resource_latest "
            + "ON resource_latest.movie_id=movie_metadata.id ";
    String HOME_CATEGORY_ORDER = "fresh,site_heat DESC,tmdb_heat DESC,best_score DESC,latest DESC,created_at DESC,id ASC";
    String HOME_GLOBAL_ORDER = HOME_CATEGORY_ORDER;

    String LIST_COLUMNS = "<script>SELECT "
            + "<choose><when test='ew.sqlSelect != null and ew.sqlSelect != &quot;&quot;'>${ew.sqlSelect}</when>"
            + "<otherwise>movie_metadata.*</otherwise></choose> ";

    // Rank by public links only. The legacy featured/home calculation stays independent.
    @Select(LIST_COLUMNS
            + "FROM movie_metadata LEFT JOIN (SELECT movie_id, MAX(updated_at) last_update, "
            + "SUM(type='DISK') disk_count, SUM(type='MAGNET') magnet_count FROM resource_link "
            + "WHERE status='ACTIVE' AND audit_status=1 AND deleted_at IS NULL "
            + "AND COALESCE(link_status,'NORMAL') &lt;&gt; 'INVALID' "
            + "AND COALESCE(source,'') &lt;&gt; '" + com.gying.movie.utils.BaiduTemporaryScope.RESOURCE_SOURCE + "' "
            + "AND COALESCE(TRIM(url),'') NOT REGEXP '^https?://[^/]+/dbt([/?#]|$)' "
            + "GROUP BY movie_id) link_stats ON link_stats.movie_id=movie_metadata.id ${ew.customSqlSegment}</script>")
    @ResultMap("mybatis-plus_MovieMetadata")
    Page<MovieMetadata> selectResourceRankedPage(Page<MovieMetadata> page, @Param("ew") Wrapper<MovieMetadata> query);

    @Select(LIST_COLUMNS
            + "FROM movie_metadata LEFT JOIN (SELECT /*+ INDEX(resource_link idx_resource_link_active_movie_cover) */ "
            + "movie_id,MAX(updated_at) resource_updated_at "
            + "FROM resource_link WHERE status='ACTIVE' AND deleted_at IS NULL "
            + "AND COALESCE(link_status,'NORMAL') &lt;&gt; 'INVALID' GROUP BY movie_id) resource_latest "
            + "ON resource_latest.movie_id=movie_metadata.id ${ew.customSqlSegment}</script>")
    @ResultMap("mybatis-plus_MovieMetadata")
    Page<MovieMetadata> selectFeaturedPage(Page<MovieMetadata> page, @Param("ew") Wrapper<MovieMetadata> query);

    @Select("WITH scored AS (SELECT /*+ INDEX(movie_metadata idx_movie_home_scored_cover) */ movie_metadata.id,movie_metadata.category,"
            + "CASE WHEN COALESCE(resource_latest.resource_updated_at,updated_at,created_at)>=DATE_SUB(NOW(),INTERVAL 30 DAY) THEN 0 ELSE 1 END fresh,"
            + "COALESCE(popularity,0) site_heat,COALESCE(tmdb_popularity,0) tmdb_heat,"
            + "GREATEST(COALESCE(douban_score,0),COALESCE(imdb_score,0),COALESCE(tmdb_vote_average,0)) best_score,"
            + "COALESCE(resource_latest.resource_updated_at,updated_at,created_at) latest,created_at "
            + "FROM movie_metadata" + RESOURCE_LATEST_JOIN + "WHERE status='ACTIVE'), "
            + "category_ranked AS (SELECT scored.*,ROW_NUMBER() OVER(PARTITION BY category ORDER BY "
            + HOME_CATEGORY_ORDER + ") category_rank,COUNT(*) OVER(PARTITION BY category) category_total FROM scored), "
            + "ranked AS (SELECT category_ranked.*,ROW_NUMBER() OVER(ORDER BY " + HOME_GLOBAL_ORDER + ") overall_rank "
            + "FROM category_ranked WHERE category_rank<=30) "
            + "SELECT movie_metadata.id,title_cn,title_en,movie_metadata.category,poster_url,year,regions,genres,popularity,"
            + "tmdb_popularity,douban_score,imdb_score,tmdb_vote_average,"
            + "CASE WHEN overall_rank<=8 THEN summary ELSE NULL END summary,"
            + "CASE WHEN movie_metadata.category='mv' THEN 'mv' WHEN movie_metadata.category='tv' THEN 'tv' "
            + "WHEN movie_metadata.category='ac' THEN 'ac' ELSE NULL END category_group,"
            + "overall_rank,category_rank,(SELECT COUNT(*) FROM movie_metadata WHERE status='ACTIVE') overall_total,category_total FROM ranked "
            + "JOIN movie_metadata ON movie_metadata.id=ranked.id "
            + "WHERE overall_rank<=8 OR (ranked.category IN ('mv','tv','ac') AND category_rank<=30)")
    List<Map<String, Object>> selectHomeCards();

    @Select("<script>" +
            "SELECT DISTINCT JSON_UNQUOTE(JSON_EXTRACT(${column}, CONCAT('$[', numbers.n, ']'))) as val " +
            "FROM movie_metadata, " +
            "(SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 " +
            " UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) numbers " +
            "WHERE ${column} IS NOT NULL " +
            "<if test='category != null and category != \"\"'> AND category = #{category} </if>" +
            "AND JSON_UNQUOTE(JSON_EXTRACT(${column}, CONCAT('$[', numbers.n, ']'))) IS NOT NULL " +
            "AND JSON_UNQUOTE(JSON_EXTRACT(${column}, CONCAT('$[', numbers.n, ']'))) != '' " +
            "ORDER BY val" +
            "</script>")
    List<String> selectDistinctJsonValues(@Param("column") String column, @Param("category") String category);

    @Select("<script>" +
            "SELECT DISTINCT CAST(year AS CHAR) as year FROM movie_metadata WHERE year IS NOT NULL " +
            "<if test='category != null and category != \"\"'> AND category = #{category} </if>" +
            "ORDER BY year DESC" +
            "</script>")
    List<String> selectDistinctYears(@Param("category") String category);
}

