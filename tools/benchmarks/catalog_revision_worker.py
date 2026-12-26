"""SQL cost screening on a marked loopback-only fixture, never a production database."""
import argparse
import hashlib
from itertools import chain
import json
import os
from pathlib import Path
import re
import statistics
import time


ROWS = 18324
RESOURCES = 28347
FIXED_TIME = '2026-12-01 00:00:00'
MOVIE_WATERMARK = "SELECT COUNT(*) c,COALESCE(MAX(updated_at),'1970-01-01') u FROM movie_metadata WHERE status='ACTIVE' AND deleted_at IS NULL"
RESOURCE_WATERMARK = "SELECT COUNT(*) c,COALESCE(MAX(updated_at),'1970-01-01') u FROM resource_link WHERE status='ACTIVE' AND audit_status=1 AND deleted_at IS NULL AND link_status='NORMAL'"
EPOCH = ('SELECT HEX(generation) generation,'
         '(SELECT COALESCE(SUM(revision),0) FROM catalog_row_revision WHERE source_kind=1) movie_revision,'
         '(SELECT COALESCE(SUM(revision),0) FROM catalog_row_revision WHERE source_kind=2) resource_revision '
         'FROM catalog_revision_generation WHERE id=1')
FULL = ('SELECT m.id,m.title_cn,m.title_en,m.year,m.category,m.poster_url,m.season,m.tmdb_type,'
        'm.series_name,m.genres,m.directors,m.actors,m.summary,m.aliases,m.regions,m.languages,m.runtime,'
        'm.douban_score,m.imdb_score,m.tmdb_vote_average,'
        'COALESCE(m.tmdb_popularity,0)+COALESCE(m.popularity,0) heat,COALESCE(rc.cnt,0) resources '
        'FROM movie_metadata m LEFT JOIN (SELECT movie_id,COUNT(*) cnt FROM resource_link '
        "WHERE status='ACTIVE' AND audit_status=1 AND deleted_at IS NULL AND link_status='NORMAL' GROUP BY movie_id) rc "
        "ON rc.movie_id=m.id WHERE m.status='ACTIVE' AND m.deleted_at IS NULL ORDER BY m.id")
READ_CASES = {
    'search-only-minute': {'movieWatermarks': 2, 'resourceWatermarks': 0, 'revisionChecks': 2},
    'ai-only-minute': {'movieWatermarks': 1, 'resourceWatermarks': 1, 'revisionChecks': 1},
    'research-only-minute': {'movieWatermarks': 1, 'resourceWatermarks': 1, 'revisionChecks': 1},
    'ai-research-minute': {'movieWatermarks': 2, 'resourceWatermarks': 2, 'revisionChecks': 2},
    'all-active-minute': {'movieWatermarks': 4, 'resourceWatermarks': 2, 'revisionChecks': 2},
}
WRITE_CASES = ('movie-update', 'resource-update', 'movie-insert-delete', 'resource-insert-delete')
CASES = (*READ_CASES, 'full-refresh', *WRITE_CASES)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def statements(path):
    content = re.sub(r'(?m)^DELIMITER[^\r\n]*', '', path.read_text(encoding='utf-8'))
    return [part.strip() for part in content.split('$$') if part.strip()]


def connect(run_id):
    require(os.environ.get('GYING_CATALOG_COST_FIXTURE') == 'network-none-tmpfs'
            and re.fullmatch('[0-9a-f]{12}', run_id), 'Only a marked isolated fixture is permitted')
    import pymysql
    database = pymysql.connect(host='127.0.0.1', port=3306, user='root', password='',
                               database='query_boundary_fixture_' + run_id, charset='utf8mb4',
                               autocommit=True, connect_timeout=3, read_timeout=120, write_timeout=120,
                               cursorclass=pymysql.cursors.DictCursor)
    try:
        with database.cursor() as cursor:
            cursor.execute('SELECT @@hostname hostname,DATABASE() database_name')
            require(cursor.fetchone() == {'hostname': 'gying-query-fixture',
                                          'database_name': 'query_boundary_fixture_' + run_id}, 'Fixture identity differs')
            cursor.execute('SELECT run_id FROM fixture_marker')
            require(cursor.fetchall() == [{'run_id': run_id}], 'Fixture marker differs')
            cursor.execute('SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ')
        return database
    except Exception:
        database.close()
        raise


def seed(database, schema_path, catalog_path, guard_path, revision_path, mode):
    from full_backend_heap_worker import catalog_rows
    schema = json.loads(schema_path.read_text(encoding='utf-8'))
    with database.cursor() as cursor:
        cursor.execute('SHOW TABLES')
        require(len(cursor.fetchall()) == 1, 'Refusing to seed an already used fixture')
        require({table['name'] for table in schema['tables']}
                == {'movie_metadata', 'resource_link', 'movie_merge_alias'}, 'Only three reviewed tables are permitted')
        cursor.execute('SET SESSION sql_mode=%s', (schema['sqlMode'],))
        for table in schema['tables']:
            require(re.match(r'CREATE TABLE `' + re.escape(table['name']) + r'`\s*\(', table['ddl']), 'Unexpected table definition')
            cursor.execute(table['ddl'])
        cursor.execute('SHOW COLUMNS FROM movie_metadata')
        columns = {row['Field'] for row in cursor.fetchall()}
        rows = catalog_rows(catalog_path)
        first = next(rows)
        fields = sorted((set(first) - {'resources', 'heat'}) & columns)
        fields.extend(['created_at', 'updated_at', 'status', 'tmdb_popularity'])
        insert_movie = 'INSERT INTO movie_metadata (' + ','.join('`' + field + '`' for field in fields) + ') VALUES (' + ','.join(['%s'] * len(fields)) + ')'
        insert_resource = ('INSERT INTO resource_link(movie_id,name,type,provider,url,url_hash,audit_status,status,link_status,created_at,updated_at) '
                           'VALUES(%s,%s,%s,%s,%s,%s,1,\'ACTIVE\',\'NORMAL\',%s,%s)')
        movie_batch, resource_batch, seen = [], [], set()
        resource_count = 0
        database.begin()
        for row in chain((first,), rows):
            require(set(row) == set(first) and row['id'] not in seen and len(seen) < ROWS
                    and re.fullmatch('[A-Za-z0-9_-]{1,64}', row['id']), 'Frozen catalog identity or fields differ')
            seen.add(row['id'])
            record = dict(row, created_at=FIXED_TIME, updated_at=FIXED_TIME, status='ACTIVE', tmdb_popularity=row['heat'])
            movie_batch.append(tuple(json.dumps(record[field], ensure_ascii=False)
                                     if isinstance(record.get(field), (list, dict)) else record.get(field) for field in fields))
            count = row['resources']
            require(type(count) is int and 0 <= count <= 200, 'Frozen resource count differs')
            resource_count += count
            for index in range(count):
                url = 'https://fixture.invalid/' + row['id'] + '/' + str(index)
                resource_batch.append((row['id'], 'fixture-resource', 'DISK', 'QUARK', url,
                                       hashlib.sha256(url.encode()).hexdigest(), FIXED_TIME, FIXED_TIME))
                if len(resource_batch) == 250:
                    cursor.executemany(insert_resource, resource_batch)
                    resource_batch.clear()
            if len(movie_batch) == 250:
                cursor.executemany(insert_movie, movie_batch)
                movie_batch.clear()
        require(len(seen) == ROWS and resource_count == RESOURCES, 'Complete frozen rows and resources are required')
        if movie_batch:
            cursor.executemany(insert_movie, movie_batch)
        if resource_batch:
            cursor.executemany(insert_resource, resource_batch)
        database.commit()
        guarded = 0
        for statement in statements(guard_path):
            match = re.search(r'CREATE TRIGGER\s+\w+\s+BEFORE\s+(?:INSERT|UPDATE)\s+ON\s+(\w+)\b', statement)
            if match and match.group(1) in ('movie_metadata', 'resource_link'):
                cursor.execute(statement)
                guarded += 1
        require(guarded == 4, 'Four existing canonical guards are required on both arms')
        started = time.perf_counter_ns()
        if mode == 'revision':
            for statement in statements(revision_path):
                cursor.execute(statement)
        migration_millis = (time.perf_counter_ns() - started) / 1e6
        cursor.execute('ANALYZE TABLE movie_metadata,resource_link,movie_merge_alias'
                       + (',catalog_row_revision,catalog_revision_generation' if mode == 'revision' else ''))
        cursor.fetchall()
        cursor.execute('SELECT ACTION_TIMING,COUNT(*) count FROM information_schema.TRIGGERS '
                       'WHERE TRIGGER_SCHEMA=DATABASE() GROUP BY ACTION_TIMING')
        counts = {row['ACTION_TIMING']: row['count'] for row in cursor.fetchall()}
        require(counts == ({'BEFORE': 4, 'AFTER': 6} if mode == 'revision' else {'BEFORE': 4}), 'Trigger counts differ')
        cursor.execute(FULL)
        require(len(cursor.fetchall()) == ROWS, 'Seeded catalog visibility differs')
        cursor.execute('SELECT VERSION() version,@@sync_binlog sync_binlog,'
                       '@@innodb_flush_log_at_trx_commit flush_at_commit,@@binlog_format binlog_format,'
                       '@@binlog_row_image row_image,@@log_bin log_bin')
        engine = cursor.fetchone()
        require(engine['log_bin'] == 1 and engine['binlog_format'] == 'ROW' and engine['row_image'] == 'FULL'
                and engine['sync_binlog'] == 1 and engine['flush_at_commit'] == 1, 'Fixture durability differs from protocol')
    return {'movies': len(seen), 'resources': resource_count, 'guards': counts,
            'migrationMillis': migration_millis, 'engine': engine, 'inputStreamed': True, 'batchMaximum': 250}


def audit(database, mode):
    with database.cursor() as cursor:
        cursor.execute(FULL)
        rows = cursor.fetchall()
        require(len(rows) == ROWS, 'Source row count changed')
        source_digest = hashlib.sha256(json.dumps(rows, ensure_ascii=False, sort_keys=True, default=str,
                                                  separators=(',', ':')).encode()).hexdigest()
        cursor.execute('SELECT id,movie_id,name FROM resource_link ORDER BY id')
        resources = cursor.fetchall()
        require(len(resources) == RESOURCES, 'Source resource count changed')
        resource_digest = hashlib.sha256(json.dumps(resources, ensure_ascii=False, sort_keys=True,
                                                    separators=(',', ':')).encode()).hexdigest()
        cursor.execute('SELECT NAME,FILE_SIZE FROM information_schema.INNODB_TABLESPACES '
                       'WHERE NAME LIKE CONCAT(DATABASE(),\'/%\') ORDER BY NAME')
        sizes = {row['NAME'].split('/', 1)[1]: int(row['FILE_SIZE']) for row in cursor.fetchall()}
        revision = None
        if mode == 'revision':
            cursor.execute(EPOCH)
            revision = cursor.fetchone()
            revision.pop('generation')
            revision = {key: str(value) for key, value in revision.items()}
            cursor.execute('SELECT source_kind,COUNT(*) count FROM catalog_row_revision GROUP BY source_kind')
            revision['ledgerRows'] = {str(row['source_kind']): row['count'] for row in cursor.fetchall()}
        cursor.execute('SHOW BINARY LOGS')
        binlog_bytes = sum(int(row['File_size']) for row in cursor.fetchall())
    return {'movies': ROWS, 'resources': RESOURCES, 'sourceDigest': source_digest, 'resourceDigest': resource_digest,
            'tableFileBytes': sizes, 'binlogBytes': binlog_bytes, 'revision': revision}


def status(cursor):
    cursor.execute("SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_os_log_written','Innodb_log_write_requests',"
                   "'Handler_read_next','Handler_read_rnd_next','Bytes_received','Bytes_sent')")
    counters = {row['Variable_name']: int(row['Value']) for row in cursor.fetchall()}
    cursor.execute('SHOW BINARY LOGS')
    counters['binlogBytes'] = sum(int(row['File_size']) for row in cursor.fetchall())
    return counters


def mysql_cpu_millis():
    text = Path('/proc/1/stat').read_text(encoding='utf-8')
    ending = text.rfind(')')
    require(text.startswith('1 (mysqld)') and ending > 0, 'Expected fixture mysqld PID namespace')
    fields = text[ending + 2:].split()
    return (int(fields[11]) + int(fields[12])) * 1000 / os.sysconf('SC_CLK_TCK')


def operation(database, cursor, case, mode, index, movie_ids):
    if case in READ_CASES:
        if mode == 'legacy':
            config = READ_CASES[case]
            for sql, expected in ((MOVIE_WATERMARK, ROWS),) * config['movieWatermarks'] + ((RESOURCE_WATERMARK, RESOURCES),) * config['resourceWatermarks']:
                cursor.execute(sql)
                require(cursor.fetchone()['c'] == expected, 'Watermark count differs')
        else:
            for _ in range(READ_CASES[case]['revisionChecks']):
                cursor.execute('START TRANSACTION READ ONLY')
                cursor.execute(EPOCH)
                epoch = cursor.fetchone()
                require(epoch is not None and epoch['movie_revision'] == ROWS
                        and epoch['resource_revision'] == RESOURCES, 'Unchanged revision differs')
                database.commit()
        return
    if case == 'full-refresh':
        cursor.execute('START TRANSACTION READ ONLY')
        if mode == 'revision':
            cursor.execute(EPOCH)
            require(cursor.fetchone() is not None, 'Revision generation is absent')
        cursor.execute(FULL)
        require(len(cursor.fetchall()) == ROWS, 'Full refresh row count differs')
        database.commit()
        return
    if case == 'movie-update':
        cursor.execute('UPDATE movie_metadata SET summary=%s,updated_at=updated_at WHERE id=%s',
                       ('cost-fixture-' + str(index), movie_ids[index % ROWS]))
        require(cursor.rowcount == 1, 'Movie update did not change exactly one row')
        return
    if case == 'resource-update':
        cursor.execute('UPDATE resource_link SET name=%s,updated_at=updated_at WHERE id=%s',
                       ('cost-fixture-' + str(index), index % RESOURCES + 1))
        require(cursor.rowcount == 1, 'Resource update did not change exactly one row')
        return
    database.begin()
    if case == 'movie-insert-delete':
        key = 'cost-fixture-new-' + str(index)
        cursor.execute("INSERT INTO movie_metadata(id,title_cn,summary,status) VALUES(%s,'隔离成本测试',%s,'ACTIVE')",
                       (key, 'x' * 1024))
        cursor.execute('DELETE FROM movie_metadata WHERE id=%s', (key,))
    else:
        key = 90000000 + index
        cursor.execute("INSERT INTO resource_link(id,movie_id,name,type,provider,url,audit_status,status,link_status) "
                       "VALUES(%s,%s,'隔离成本测试','DISK','QUARK','https://fixture.invalid/new',1,'ACTIVE','NORMAL')",
                       (key, movie_ids[index % ROWS]))
        cursor.execute('DELETE FROM resource_link WHERE id=%s', (key,))
    require(cursor.rowcount == 1, 'Fixture deletion did not affect exactly one row')
    database.commit()


def measure(database, mode, case, count):
    require(case in CASES and type(count) is int and 1 <= count <= 1000, 'Unknown or unbounded work')
    samples = []
    with database.cursor() as cursor:
        cursor.execute('SELECT id FROM movie_metadata ORDER BY id')
        movie_ids = [row['id'] for row in cursor.fetchall()]
        require(len(movie_ids) == ROWS, 'Fixture metadata size differs')
        warmups = 2 if case == 'full-refresh' else 50
        for index in range(-warmups, 0):
            operation(database, cursor, case, mode, index, movie_ids)
        before = status(cursor)
        mysql_cpu_start = mysql_cpu_millis()
        cpu_start = time.process_time_ns()
        for index in range(count):
            started = time.perf_counter_ns()
            operation(database, cursor, case, mode, index, movie_ids)
            samples.append((time.perf_counter_ns() - started) / 1e6)
        process_cpu_millis = (time.process_time_ns() - cpu_start) / 1e6
        mysql_process_cpu_millis = mysql_cpu_millis() - mysql_cpu_start
        require(mysql_process_cpu_millis >= 0, 'MySQL CPU counter regressed')
        after = status(cursor)
    ordered = sorted(samples)
    return {'case': case, 'successes': count, 'failures': 0, 'warmups': warmups, 'samplesMillis': samples,
            'medianMillis': statistics.median(samples), 'p95Millis': ordered[(95 * count + 99) // 100 - 1],
            'workerProcessCpuMillis': process_cpu_millis,
            'mysqlProcessCpuMillis': mysql_process_cpu_millis,
            'cpuCounterResolutionMillis': 1000 / os.sysconf('SC_CLK_TCK'),
            'sqlCounterDelta': {key: after[key] - before[key] for key in before},
            'measurementScope': 'SQL round trips, transactions, fetch/decode and checks; no HTTP/JVM'}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run-id', required=True)
    parser.add_argument('--mode', choices=('legacy', 'revision'), required=True)
    parser.add_argument('--action', choices=('seed', 'audit', 'measure'), required=True)
    parser.add_argument('--case', choices=CASES)
    parser.add_argument('--count', type=int)
    args = parser.parse_args()
    database = connect(args.run_id)
    try:
        if args.action == 'seed':
            result = seed(database, Path('/schema.json'), Path('/catalog.json'), Path('/guards.sql'), Path('/revision.sql'), args.mode)
        elif args.action == 'audit':
            result = audit(database, args.mode)
        else:
            result = measure(database, args.mode, args.case, args.count)
        print(json.dumps(result, ensure_ascii=False, default=str))
    finally:
        database.close()


if __name__ == '__main__':
    main()
