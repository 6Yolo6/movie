-- Add online covering indexes for verified hot read queries (requires DBA/admin session & pre-DDL backup).
-- Targets verified via live EXPLAIN ANALYZE on 2026-12-21:
--   1. resource_operation_log (user_id, operation_type, status, created_at, movie_id): eliminates 34k-row full index scan (205.6 ms -> < 1 ms).
--   2. resource_link (status, deleted_at, movie_id, link_status, audit_status, updated_at): eliminates temp table & 28.6k PK lookups in resource_latest/watermark/snapshot (140-220 ms -> ~10-15 ms).
--   3. movie_metadata (status, deleted_at, updated_at): eliminates 18.5k PK lookups in catalogWatermark (83.8 ms -> ~5 ms).
--   4. movie_metadata (status, category, popularity, tmdb_popularity, douban_score, imdb_score, tmdb_vote_average, updated_at, created_at): covers scored/featured reads without wide clustered rows.
--
-- Rollback statements (if needed):
--   ALTER TABLE resource_operation_log DROP INDEX idx_resource_op_user_view_cover, ALGORITHM=INPLACE, LOCK=NONE;
--   ALTER TABLE resource_link DROP INDEX idx_resource_link_active_movie_cover, ALGORITHM=INPLACE, LOCK=NONE;
--   ALTER TABLE movie_metadata DROP INDEX idx_movie_status_deleted_updated, ALGORITHM=INPLACE, LOCK=NONE;
--   ALTER TABLE movie_metadata DROP INDEX idx_movie_home_scored_cover, ALGORITHM=INPLACE, LOCK=NONE;

SET @schema_name = DATABASE();

SET @sql = (
    SELECT IF(COUNT(*) = 0,
        'ALTER TABLE resource_operation_log ADD INDEX idx_resource_op_user_view_cover (user_id, operation_type, status, created_at, movie_id), ALGORITHM=INPLACE, LOCK=NONE',
        'SELECT 1')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = @schema_name
      AND TABLE_NAME = 'resource_operation_log'
      AND INDEX_NAME = 'idx_resource_op_user_view_cover'
);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(COUNT(*) = 0,
        'ALTER TABLE resource_link ADD INDEX idx_resource_link_active_movie_cover (status, deleted_at, movie_id, link_status, audit_status, updated_at), ALGORITHM=INPLACE, LOCK=NONE',
        'SELECT 1')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = @schema_name
      AND TABLE_NAME = 'resource_link'
      AND INDEX_NAME = 'idx_resource_link_active_movie_cover'
);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(COUNT(*) = 0,
        'ALTER TABLE movie_metadata ADD INDEX idx_movie_status_deleted_updated (status, deleted_at, updated_at), ALGORITHM=INPLACE, LOCK=NONE',
        'SELECT 1')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = @schema_name
      AND TABLE_NAME = 'movie_metadata'
      AND INDEX_NAME = 'idx_movie_status_deleted_updated'
);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(COUNT(*) = 0,
        'ALTER TABLE movie_metadata ADD INDEX idx_movie_home_scored_cover (status, category, popularity, tmdb_popularity, douban_score, imdb_score, tmdb_vote_average, updated_at, created_at), ALGORITHM=INPLACE, LOCK=NONE',
        'SELECT 1')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = @schema_name
      AND TABLE_NAME = 'movie_metadata'
      AND INDEX_NAME = 'idx_movie_home_scored_cover'
);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
