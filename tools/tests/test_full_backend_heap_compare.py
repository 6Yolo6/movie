import ast
import base64
import hashlib
import hmac
import importlib.util
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'maintenance'))
SPEC = importlib.util.spec_from_file_location('full_backend_heap_compare', ROOT / 'maintenance/full_backend_heap_compare.py')
HOST = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(HOST)
WORKER = HOST.WORKER


class FullBackendHeapBoundaryTest(unittest.TestCase):
    def rows(self, application=False):
        results = []
        kinds = WORKER.APPLICATION_KINDS if application else WORKER.KINDS
        for iteration in range(1, 4):
            for mode in ('baseline', 'candidate'):
                results.append({'round': iteration, 'mode': mode, 'complete': True, 'expectedCases': list(kinds),
                                'loads': [{'case': kind, 'samples': 1000, 'successful': 1000, 'failures': 0, 'digest': 'fixture-digest', 'p95Ms': 10, 'backendCpuUsec': 1000} for kind in kinds],
                                'idle': [{'cgroupMemoryBytes': 100 if mode == 'baseline' else 70, 'rssKiB': 100 if mode == 'baseline' else 70}], 'afterLoad': {'cgroupPeakBytes': 200}})
        return results

    def capacity_rows(self):
        results = []
        for iteration in range(1, 4):
            loads = []
            for concurrency in (1, 2, 4):
                for kind in WORKER.KINDS:
                    loads.append({'case': kind, 'concurrency': concurrency, 'samples': 1000,
                                  'successful': 1000, 'failures': 0, 'scheduledRps': 16,
                                  'pacedRps': 16, 'achievedRps': 15.5, 'dispatchDelayP95Ms': 2.5,
                                  'p95Ms': 10, 'p99Ms': 12, 'backendCpuUsec': 10000})
            results.append({'round': iteration, 'mode': 'baseline', 'complete': True, 'loads': loads})
        return results

    def research_rate_rows(self):
        results = []
        rates = (2.0, 4.0, 6.0, 8.0)
        for iteration in range(1, 4):
            loads = []
            for concurrency in (1, 2, 4):
                for rate in rates:
                    loads.append({'case': 'research', 'concurrency': concurrency, 'samples': 250,
                                  'successful': 250, 'failures': 0, 'scheduledRps': rate,
                                  'pacedRps': rate, 'achievedRps': rate * .95, 'dispatchDelayP95Ms': 2.5,
                                  'p95Ms': 150, 'p99Ms': 200, 'backendCpuUsec': 10000,
                                  'mysqlCpuUsec': 5000, 'digest': 'a' * 64,
                                  'sqlStatementDelta': {'statementCount': 2000, 'statementTimerPicoseconds': 1000000,
                                                        'rowsExamined': 20000, 'rowsSent': 2000, 'digestCount': 4},
                                  'cpuAttribution': {'processCpuSeconds': 0.8}})
            results.append({'round': iteration, 'mode': 'baseline', 'complete': True, 'loads': loads})
        return results

    def test_schema_export_is_valid_python_and_read_only(self):
        syntax = ast.parse(HOST.SCHEMA_QUERY)
        self.assertIn('SET SESSION TRANSACTION READ ONLY', HOST.SCHEMA_QUERY)
        statements = []
        for node in ast.walk(syntax):
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) and node.func.attr == 'execute':
                expression = node.args[0]
                while isinstance(expression, ast.BinOp):
                    expression = expression.left
                self.assertIsInstance(expression, ast.Constant)
                statements.append(expression.value)
        self.assertGreater(len(statements), 5)
        for statement in statements:
            self.assertTrue(statement.startswith(('SHOW ', 'SELECT ', 'SET SESSION TRANSACTION READ ONLY', 'START TRANSACTION READ ONLY')))

    def test_all_ten_workloads_use_only_relative_fixture_api_paths(self):
        self.assertEqual(10, len(WORKER.KINDS))
        for kind in WORKER.KINDS:
            path, method, body, bridge = WORKER.specification(kind, 1, ['fixture-movie'])
            self.assertTrue(path.startswith('/api/'))
            self.assertNotIn('://', path)
        with self.assertRaises(ValueError):
            WORKER.specification('production', 1, ['fixture-movie'])

    def test_capacity_fixture_matches_current_public_cache_headers(self):
        self.assertEqual('public, max-age=30, stale-while-revalidate=60', WORKER.expected_cache_control('home'))
        self.assertEqual('public, max-age=60, stale-while-revalidate=120', WORKER.expected_cache_control('filters'))
        self.assertEqual('no-store', WORKER.expected_cache_control('card'))
        self.assertEqual('no-store', WORKER.expected_cache_control('research'))

    def homepage(self):
        def page(size, category, total, summary=False):
            records = [{'id': category + str(index), 'category': category} for index in range(size)]
            if summary:
                records[0]['summary'] = 'fixture summary'
            return {'current': 1, 'size': size, 'total': total, 'pages': (total + size - 1) // size, 'records': records}
        return {'recentHot': page(8, 'mv', 18324, True), 'mv': page(30, 'mv', 11296),
                'tv': page(30, 'tv', 4786), 'ac': page(30, 'ac', 2242)}

    def test_home_workload_preserves_four_page_contracts_and_checks_the_real_route(self):
        path, method, body, bridge = WORKER.specification('home', 1, ['fixture-movie'])
        self.assertEqual('/api/movies/home', path)
        self.assertEqual(('GET', None, False), (method, body, bridge))
        value = self.homepage()
        self.assertTrue(WORKER.valid_home(value))
        broken = json.loads(json.dumps(value))
        broken['tv']['records'][0]['category'] = 'mv'
        self.assertFalse(WORKER.valid_home(broken))
        broken = json.loads(json.dumps(value))
        broken['ac']['records'][0]['summary'] = 'not allowed'
        self.assertFalse(WORKER.valid_home(broken))
        broken = json.loads(json.dumps(value))
        broken['recentHot']['records'][2] = dict(broken['recentHot']['records'][0])
        self.assertFalse(WORKER.valid_home(broken))
        for field, replacement in (('current', True), ('pages', 1), ('total', 11295), ('records', [])):
            broken = self.homepage()
            broken['mv'][field] = replacement
            self.assertFalse(WORKER.valid_home(broken))
        for field, replacement in (('id', 'other'), ('category', 'tv'), ('summary', None), ('titleCn', 'other')):
            broken = self.homepage()
            broken['recentHot']['records'][0][field] = replacement
            self.assertFalse(WORKER.valid_home(broken))

    def test_home_probe_requires_one_sql_execution_then_no_catalog_reads(self):
        fetched = [{'OBJECT_NAME': name, 'COUNT_FETCH': 0} for name in ('movie_metadata', 'resource_link')]
        updated = [dict(row, COUNT_FETCH=100) for row in fetched]
        query = {'ROWS_SENT': 90, 'TIMER_WAIT': 1000}
        for first, second, last, valid in (([query], [], updated, True), ([], [], updated, False),
                                          ([query, query], [], updated, False), ([query], [query], updated, False),
                                          ([query], [], fetched, False)):
            with patch.object(WORKER, 'connection') as connect, patch.object(WORKER.Client, 'request') as request:
                cursor = connect.return_value.cursor.return_value.__enter__.return_value
                cursor.fetchall.side_effect = [fetched, updated, first, updated, last, second]
                request.return_value = (200, self.homepage(), 10, 2048, WORKER.HOME_CACHE_CONTROL)
                if valid:
                    probes = WORKER.home_probe({'globalRate': 1200})
                    self.assertEqual(['miss', 'hit'], [item['phase'] for item in probes])
                    self.assertEqual(probes[0]['digest'], probes[1]['digest'])
                    request.assert_called_with('/api/movies/home', authorization=False)
                else:
                    with self.assertRaises(RuntimeError):
                        WORKER.home_probe({'globalRate': 1200})
                connect.return_value.close.assert_called_once()

    def test_context_cannot_target_an_existing_production_database(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'context.json'
            value = {'runId': 'abcdef012345', 'database': 'gying_movie'}
            path.write_text(json.dumps(value))
            with patch.dict(os.environ, {'GYING_HEAP_FIXTURE': 'internal-network-mysql'}):
                with self.assertRaises(ValueError):
                    WORKER.context(path)
            value['database'] = 'heap_fixture_abcdef012345'
            path.write_text(json.dumps(value))
            with patch.dict(os.environ, {'GYING_HEAP_FIXTURE': ''}):
                with self.assertRaises(ValueError):
                    WORKER.context(path)

    def test_synthetic_jwt_has_signed_identity_and_stable_session_identifier(self):
        value = {'runId': 'abcdef012345', 'jwtIssuedAt': 1000, 'jwtSecret': 'fixture-synthetic-signing-material'}
        token, identifier = WORKER.jwt(value, 2)
        header, payload, signature = token.split('.')
        decoded = json.loads(base64.urlsafe_b64decode(payload + '=' * (-len(payload) % 4)))
        self.assertEqual(2, decoded['id'])
        self.assertEqual(identifier, decoded['jti'])
        self.assertEqual('USER', decoded['role'])
        expected = hmac.new(value['jwtSecret'].encode(), (header + '.' + payload).encode(), hashlib.sha256).digest()
        self.assertEqual(expected, base64.urlsafe_b64decode(signature + '=' * (-len(signature) % 4)))

    def test_canonicalization_does_not_hide_business_or_unknown_timestamp_fields(self):
        value = {'queriedAt': 'variable', 'indexGeneration': 2, 'updatedAt': 'business-date', 'nested': [{'id': 'movie', 'status': 'ACTIVE'}]}
        self.assertEqual({'updatedAt': 'business-date', 'nested': [{'id': 'movie', 'status': 'ACTIVE'}]}, WORKER.canonical(value))

    def test_fixture_gates_never_grant_production_admission(self):
        result = HOST.compare(self.rows(), 1000, 3)
        self.assertTrue(result['fullFixtureGatePassed'])
        self.assertFalse(result['productionReady'])
        rows = self.rows()[:2]
        for row in rows:
            for load in row['loads']:
                load['samples'] = 10
                load['successful'] = 10
        self.assertFalse(HOST.compare(rows, 10, 1)['fullFixtureGatePassed'])

    def test_cpu_diagnostic_keeps_fixed_samples_but_cannot_pass_the_full_matrix(self):
        self.assertEqual(HOST.comparison_matrix(False, False), (1000, 3, 3))
        self.assertEqual(HOST.comparison_matrix(True, False), (10, 1, 1))
        self.assertEqual(HOST.comparison_matrix(False, True), (1000, 1, 3))
        with self.assertRaises(ValueError):
            HOST.comparison_matrix(True, True)
        result = HOST.compare(self.rows(application=True)[:2], 1000, 1, application_work=True)
        self.assertTrue(result['correctnessPassed'])
        self.assertTrue(result['performancePassed'])
        self.assertFalse(result['sufficientSamples'])
        self.assertFalse(result['fullFixtureGatePassed'])
        self.assertFalse(result['productionReady'])

    def test_capacity_baseline_requires_complete_policy_capped_open_loop_runs(self):
        self.assertEqual((1000, 3, 0), HOST.comparison_matrix(False, False, True))
        report = HOST.capacity_baseline(self.capacity_rows(), 1000, 3, 16, 16)
        self.assertTrue(report['entryPolicyBound'])
        self.assertFalse(report['capacityUpperBoundEstablished'])
        self.assertFalse(report['productionReady'])
        for mutate in (
            lambda rows: rows[0]['loads'].pop(),
            lambda rows: rows[0]['loads'].__setitem__(1, rows[0]['loads'][0]),
            lambda rows: rows[1]['loads'][0].update(scheduledRps=20),
            lambda rows: rows[2]['loads'][0].update(dispatchDelayP95Ms=float('nan')),
            lambda rows: rows[2]['loads'][0].update(p95Ms=float('inf')),
        ):
            rows = self.capacity_rows()
            mutate(rows)
            with self.assertRaises(ValueError):
                HOST.capacity_baseline(rows, 1000, 3, 16, 16)

    def test_research_rate_diagnostic_requires_complete_sql_and_jvm_cpu_measurements(self):
        self.assertEqual((250, 3, 0), HOST.comparison_matrix(False, False, False, True))
        self.assertEqual((10, 3, 0), HOST.comparison_matrix(False, False, False, True, 10))
        rows = self.research_rate_rows()
        report = HOST.research_rate_diagnostic(rows, 250, 3, (2.0, 4.0, 6.0, 8.0))
        self.assertTrue(report['responseDigestsStable'])
        self.assertTrue(report['sqlStatementTimersAreWallTime'])
        self.assertFalse(report['productionReady'])
        self.assertEqual(12, len(report['medianByRateAndConcurrency']))
        self.assertEqual(2.0, report['medianByRateAndConcurrency'][0]['scheduledRps'])
        cached = self.research_rate_rows()
        cached[0]['loads'][0].update(mysqlCpuUsec=0, sqlStatementDelta={
            'statementCount': 0, 'statementTimerPicoseconds': 0, 'rowsExamined': 0, 'rowsSent': 0, 'digestCount': 0})
        self.assertTrue(HOST.research_rate_diagnostic(cached, 250, 3, (2.0, 4.0, 6.0, 8.0))['responseDigestsStable'])
        for mutate in (
            lambda result: result['loads'].pop(),
            lambda result: result['loads'][0].update(sqlStatementDelta={'statementCount': 0}),
            lambda result: result['loads'][1].update(cpuAttribution={}),
            lambda result: result['loads'][2].update(digest='b' * 64),
        ):
            changed = self.research_rate_rows()
            mutate(changed[0])
            with self.assertRaises(ValueError):
                HOST.research_rate_diagnostic(changed, 250, 3, (2.0, 4.0, 6.0, 8.0))

    def test_mysql_statement_summary_is_database_scoped_and_contains_no_sql_text(self):
        with patch.object(HOST, 'owned'), patch.object(HOST, 'call', return_value=b'100\t2000000\t300\t400\t5\n') as command:
            result = HOST.mysql_statement_counters('a' * 64, 'abcdef012345', 'heap_fixture_abcdef012345')
        self.assertEqual({'statementCount': 100, 'statementTimerPicoseconds': 2000000,
                          'rowsExamined': 300, 'rowsSent': 400, 'digestCount': 5}, result)
        self.assertIn("SCHEMA_NAME='heap_fixture_abcdef012345'", command.call_args.args[0][-1])
        self.assertNotIn('SQL_TEXT', command.call_args.args[0][-1])
        with patch.object(HOST, 'owned'), patch.object(HOST, 'call') as command:
            with self.assertRaises(ValueError):
                HOST.mysql_statement_counters('a' * 64, 'abcdef012345', 'production')
        command.assert_not_called()

    def test_fixture_counter_delta_rejects_reset_and_changed_fields(self):
        self.assertEqual({'queries': 2}, HOST.counter_delta({'queries': 3}, {'queries': 5}))
        with self.assertRaises(ValueError):
            HOST.counter_delta({'queries': 3}, {'queries': 2})
        with self.assertRaises(ValueError):
            HOST.counter_delta({'queries': 3}, {'other': 5})

    def test_research_flight_recording_requires_a_complete_ttl_window_and_http_samples(self):
        load = {'case': 'research', 'concurrency': 1, 'scheduledRps': 4, 'samples': 320, 'successful': 320,
                'failures': 0, 'windowStartEpochNs': 1, 'windowEndEpochNs': 80_000_000_000}
        row = {'mode': 'baseline', 'complete': True, 'loads': [load]}
        with tempfile.TemporaryDirectory() as directory, patch.object(HOST, 'call') as command:
            recording = Path(directory) / 'recording.jfr'
            recording.write_bytes(b'fixture')
            command.return_value = b'allocationSamples\thttp\t5\nallocationWeight.role\thttp\t20\nexecutionSamples.role\thttp\t8\n'
            result = HOST.research_flight_summary(row, recording, 'Summary.java')
            self.assertFalse(result['productionReady'])
            self.assertEqual(20, result['metrics']['allocationWeight.role']['http'])
            command.return_value = b'allocationSamples\tother\t3\n'
            with self.assertRaises(ValueError):
                HOST.research_flight_summary(row, recording, 'Summary.java')
            command.reset_mock()
            for change in ({'successful': 319}, {'windowEndEpochNs': 30_000_000_000}, {'case': 'detail'}):
                with self.assertRaises(ValueError):
                    HOST.research_flight_summary({**row, 'loads': [{**load, **change}]}, recording, 'Summary.java')
            command.assert_not_called()

    def test_research_rate_mode_rejects_candidate_artifacts_before_docker(self):
        arguments = ['full_backend_heap_compare.py', '--catalog', 'unused-input.json', '--output', 'unused-output',
                     '--research-rate-diagnostic', '--candidate-jar', 'candidate.jar', '--screen-evidence', 'screen.json']
        with patch.object(sys, 'argv', arguments), patch.object(HOST, 'call') as command, patch('sys.stderr'):
            with self.assertRaises(SystemExit) as error:
                HOST.main()
        self.assertEqual(error.exception.code, 2)
        command.assert_not_called()

    def test_research_rate_sample_limit_is_checked_before_docker(self):
        arguments = ['full_backend_heap_compare.py', '--catalog', 'unused-input.json', '--output', 'unused-output',
                     '--research-rate-diagnostic', '--rate-samples', '9']
        with patch.object(sys, 'argv', arguments), patch.object(HOST, 'call') as command, patch('sys.stderr'):
            with self.assertRaises(SystemExit) as error:
                HOST.main()
        self.assertEqual(error.exception.code, 2)
        command.assert_not_called()

    def test_capacity_mode_rejects_candidate_artifacts_before_docker(self):
        arguments = ['full_backend_heap_compare.py', '--catalog', 'unused-input.json', '--output', 'unused-output',
                     '--capacity-baseline', '--candidate-jar', 'candidate.jar', '--screen-evidence', 'screen.json']
        with patch.object(sys, 'argv', arguments), patch.object(HOST, 'call') as command, patch('sys.stderr'):
            with self.assertRaises(SystemExit) as error:
                HOST.main()
        self.assertEqual(error.exception.code, 2)
        command.assert_not_called()

    def test_capacity_arrivals_are_open_loop_and_remain_inside_rate_cap(self):
        self.assertEqual((10, 10.25, 10.5, 10.75), WORKER.arrival_schedule(10, 4, 4))
        with self.assertRaises(ValueError):
            WORKER.arrival_schedule(10, 0, 4)
        with self.assertRaises(ValueError):
            WORKER.arrival_schedule(10, 4, 0)
        self.assertEqual(16, WORKER.Client({'globalRate': 1200}, 16).rate)
        with self.assertRaises(ValueError):
            WORKER.Client({'globalRate': 1200}, 16.01)

    def test_capacity_uses_only_verified_current_runtime_arguments(self):
        options = ('-Duser.timezone=Asia/Shanghai -Xms128m -Xmx512m -XX:MaxMetaspaceSize=160m '
                   '-XX:ReservedCodeCacheSize=96m -Xss512k -XX:ActiveProcessorCount=4 -XX:+UseG1GC '
                   '-XX:MaxGCPauseMillis=200 -XX:G1PeriodicGCInterval=300000 -XX:+G1PeriodicGCInvokesConcurrent '
                   '-XX:+UseStringDeduplication -XX:+ExitOnOutOfMemoryError -Dio.netty.allocator.numDirectArenas=1 '
                   '-Dio.netty.allocator.numHeapArenas=1 -Dio.netty.allocator.maxOrder=8')
        memory_flags = [option for option in options.split() if HOST.JVM_FLAG.fullmatch(option)]
        selected = HOST.current_runtime_options({'JAVA_OPTS': options}, {'memoryFlags': memory_flags})
        self.assertEqual(options.split(), selected)
        with self.assertRaises(ValueError):
            HOST.current_runtime_options({'JAVA_OPTS': options + ' -Dfixture-secret=value'}, {'memoryFlags': memory_flags})
        with self.assertRaises(ValueError):
            HOST.current_runtime_options({'JAVA_OPTS': options}, {'memoryFlags': memory_flags[:-1]})

    def test_cpu_diagnostic_rejects_missing_artifact_before_docker_or_filesystem_actions(self):
        arguments = ['full_backend_heap_compare.py', '--catalog', 'unused-input.json', '--output', 'unused-output', '--cpu-diagnostic']
        with patch.object(sys, 'argv', arguments), patch.object(HOST, 'call') as command, patch('sys.stderr'):
            with self.assertRaises(SystemExit) as error:
                HOST.main()
        self.assertEqual(error.exception.code, 2)
        command.assert_not_called()

    def test_recommendation_cannot_run_without_its_own_screened_artifact(self):
        arguments = ['full_backend_heap_compare.py', '--catalog', 'unused-input.json', '--output', 'unused-output', '--application', 'recommendation']
        with patch.object(sys, 'argv', arguments), patch.object(HOST, 'call') as command, patch('sys.stderr'):
            with self.assertRaises(SystemExit) as error:
                HOST.main()
        self.assertEqual(error.exception.code, 2)
        command.assert_not_called()

    def test_home_matrix_rejects_missing_screened_mapper_before_system_inspection(self):
        arguments = ['full_backend_heap_compare.py', '--catalog', 'unused-input.json', '--output', 'unused-output', '--application', 'home']
        with patch.object(sys, 'argv', arguments), patch.object(HOST, 'call') as command, patch('sys.stderr'):
            with self.assertRaises(SystemExit) as error:
                HOST.main()
        self.assertEqual(error.exception.code, 2)
        command.assert_not_called()

    def test_recommendation_matrix_cannot_omit_personalized_http_work(self):
        rows = self.rows(application=True)
        with self.assertRaises(ValueError):
            HOST.compare(rows, 1000, 3, application_work=True, recommendation_work=True)
        for row in rows:
            row['expectedCases'] = list(WORKER.RECOMMENDATION_KINDS)
            row['loads'].append(dict(row['loads'][-1], case='recommendations-personalized'))
        self.assertTrue(HOST.compare(rows, 1000, 3, application_work=True, recommendation_work=True)['fullFixtureGatePassed'])

    def test_synthetic_profiles_are_bounded_unique_and_stay_inside_fixture_users(self):
        identifiers = ['fixture-' + str(index) for index in range(18324)]
        favorites = WORKER.recommendation_favorites(identifiers)
        self.assertEqual(len(favorites), 49152)
        self.assertEqual(len({(user, movie) for user, movie, _ in favorites}), 49152)
        self.assertEqual({user for user, _, _ in favorites}, set(range(1, 513)))
        self.assertTrue(all(movie in identifiers for _, movie, _ in favorites))
        for invalid in (identifiers[:99], identifiers + [identifiers[0]], ['invalid/id'] * 100):
            with self.assertRaises(ValueError):
                WORKER.recommendation_favorites(invalid)

    def test_profile_seed_uses_the_marker_checked_fixture_connection_and_bounded_batches(self):
        class FakeCursor:
            def __init__(self):
                self.rows = 0
                self.batch_sizes = []
            def __enter__(self): return self
            def __exit__(self, *_): return False
            def execute(self, sql):
                if sql != 'SELECT COUNT(*) AS total FROM user_favorite':
                    raise AssertionError('Unexpected SQL')
            def fetchone(self): return {'total': self.rows}
            def executemany(self, sql, values):
                if not sql.startswith('INSERT INTO user_favorite '):
                    raise AssertionError('Unexpected mutation')
                self.rows += len(values)
                self.batch_sizes.append(len(values))
        cursor = FakeCursor()
        class FakeConnection:
            def cursor(self): return cursor
            def commit(self): self.committed = True
            def close(self): self.closed = True
        database = FakeConnection()
        context = {'runId': 'abcdef012345'}
        with patch.object(WORKER, 'connection', return_value=database) as connect:
            result = WORKER.seed_recommendation_profiles(context, ['fixture-' + str(index) for index in range(18324)])
        connect.assert_called_once_with(context)
        self.assertEqual(result['favoriteRows'], 49152)
        self.assertLessEqual(max(cursor.batch_sizes), 250)
        self.assertTrue(database.committed)
        self.assertTrue(database.closed)

    def test_cpu_attribution_cannot_discount_the_cgroup_cpu_gate(self):
        rows = self.rows(application=True)
        rows[1]['loads'][0].update(backendCpuUsec=1100, cpuAttribution={'threadCpuSeconds': {'compiler': 10, 'http': 0}})
        self.assertFalse(HOST.compare(rows, 1000, 3, application_work=True)['performancePassed'])

    def test_process_cpu_read_is_opt_in_and_preserves_existing_snapshot_fields(self):
        identifier = 'a' * 64
        counters = b'usage_usec 1000\nMEMORY\n1024\n2048\nEVENTS\noom 0\nMEMSTAT\nanon 512\nfile 256\nRSS\nVmRSS: 15 kB\nRssAnon: 10 kB\nRssFile: 5 kB\nRssShmem: 0 kB\n'
        for clock_ticks in (None, 100):
            payloads = [b'fixture-perf', counters] + ([b'fixture-cpu'] if clock_ticks is not None else [])
            with patch.object(HOST, 'owned'), patch.object(HOST, 'parse_perf'), patch.object(HOST, 'memory_summary', return_value={}), \
                    patch.object(HOST, 'call', side_effect=payloads) as command, patch.object(HOST, 'parse_process_cpu', return_value={'fixture': True}) as parse_cpu:
                result = HOST.snapshot(identifier, 'fixture-run', clock_ticks)
            self.assertEqual(result['cgroupCpuUsec'], 1000)
            self.assertEqual(result['rssKiB'], 15)
            if clock_ticks is None:
                self.assertNotIn('processCpu', result)
                self.assertEqual(command.call_count, 2)
                parse_cpu.assert_not_called()
            else:
                self.assertEqual(result['processCpu'], {'fixture': True})
                self.assertEqual(result['clockTicksPerSecond'], 100)
                self.assertEqual(command.call_args.args[0], ['docker', 'exec', identifier, 'sh', '-c', HOST.READ_PROCESS_CPU])
                parse_cpu.assert_called_once_with('fixture-cpu')

    def test_missing_workload_cannot_be_hidden_by_zip(self):
        rows = self.rows()
        rows[0]['loads'].pop()
        rows[1]['loads'].pop()
        with self.assertRaises(ValueError):
            HOST.compare(rows, 1000, 3)

    def test_incomplete_duplicate_or_nonfinite_results_cannot_pass(self):
        rows = self.rows()
        rows[1] = rows[0]
        with self.assertRaises(ValueError):
            HOST.compare(rows, 1000, 3)
        for value in (float('nan'), float('inf'), 0, -1):
            rows = self.rows()
            rows[1]['loads'][0]['p95Ms'] = value
            with self.assertRaises(ValueError):
                HOST.compare(rows, 1000, 3)
        rows = self.rows()
        rows[1]['loads'][0]['successful'] = 999
        with self.assertRaises(ValueError):
            HOST.compare(rows, 1000, 3)

    def test_catalog_stream_matches_json_across_chunk_and_unicode_boundaries(self):
        values = [{'id': 'fixture-one', 'summary': '影片' * 40000, 'actors': ['演员一', '演员二']}, {'id': 'fixture-two', 'summary': 'escaped"value\\'}]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'catalog.json'
            path.write_text(json.dumps(values, ensure_ascii=False), encoding='utf-8')
            self.assertEqual(values, list(WORKER.catalog_rows(path)))
            path.write_text(' [ ] \n', encoding='utf-8')
            self.assertEqual([], list(WORKER.catalog_rows(path)))

    def test_catalog_stream_rejects_partial_nonobject_and_trailing_data(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'catalog.json'
            for text in ('{}', '[{}', '[{},]', '[1]', '[{}] {}', '[{"id":', '[{} {}]'):
                path.write_text(text, encoding='utf-8')
                with self.assertRaises(ValueError):
                    list(WORKER.catalog_rows(path))

    def test_documents_workload_covers_the_complete_catalog_with_valid_api_page_size(self):
        path, *_ = WORKER.specification('documents', 183, ['fixture-movie'])
        self.assertIn('page=184', path)
        self.assertIn('size=100', path)

    def test_correctness_latency_cpu_and_memory_fail_independently(self):
        for field, value in (('digest', 'different'), ('p95Ms', 13), ('backendCpuUsec', 1100)):
            rows = self.rows()
            rows[1]['loads'][0][field] = value
            self.assertFalse(HOST.compare(rows, 1000, 3)['fullFixtureGatePassed'])
        rows = self.rows()
        rows[1]['idle'][-1]['cgroupMemoryBytes'] = 95
        self.assertFalse(HOST.compare(rows, 1000, 3)['fullFixtureGatePassed'])

    def test_cgroup_charge_reduction_without_process_rss_reduction_is_not_admitted(self):
        rows = self.rows()
        rows[1]['idle'][-1]['rssKiB'] = 100
        result = HOST.compare(rows, 1000, 3)
        self.assertFalse(result['fullFixtureGatePassed'])
        self.assertEqual(1, result['pairs'][0]['idleRssRatio'])

    def test_application_mode_retains_no_growth_and_previous_context_gates(self):
        rows = self.rows(application=True)
        for row in rows:
            if row['mode'] == 'candidate':
                row['idle'][-1].update(cgroupMemoryBytes=102, rssKiB=102)
        result = HOST.compare(rows, 1000, 3, application_work=True)
        self.assertTrue(result['fullFixtureGatePassed'])
        self.assertEqual(result['comparisonKind'], 'research-work')
        self.assertFalse(result['productionReady'])
        rows[1]['idle'][-1]['rssKiB'] = 106
        self.assertFalse(HOST.compare(rows, 1000, 3, application_work=True)['fullFixtureGatePassed'])
        with self.assertRaises(ValueError):
            HOST.compare(self.rows(), 1000, 3, application_work=True)

    def test_previous_context_is_created_through_server_jobs_and_leases(self):
        class FakeClient:
            value = {'runId': 'abcdef012345'}
            def __init__(self, forged=False):
                self.calls = []
                self.submits = 0
                self.claims = 0
                self.forged = forged
            def request(self, path, method='GET', body=None, **options):
                self.calls.append((path, method, body, options))
                if path == '/api/ai/query':
                    self.submits += 1
                    return 202, {'jobId': 'parent' if self.submits == 1 else 'child'}, 0, 0, 'no-store'
                if path == '/api/internal/ai/claim':
                    self.claims += 1
                    return 200, {'jobId': 'parent' if self.claims == 1 else 'child', 'lease': 'synthetic-lease',
                                 'request': {'context': {'candidateIds': ['forged'] if self.forged else ['one','two']}}}, 0, 0, 'no-store'
                if path == '/api/internal/ai/catalog/query':
                    return 200, {'movies': [{'id': 'one'}, {'id': 'two'}]}, 0, 0, 'no-store'
                return 200, {'status': 'SUCCEEDED'}, 0, 0, 'no-store'
        client = FakeClient()
        previous = WORKER.prepare_previous(client)
        self.assertEqual(previous['candidateIds'], ['one', 'two'])
        self.assertEqual(previous['jobId'], 'child')
        self.assertTrue(all(path.startswith('/api/') and '://' not in path for path, *_ in client.calls))
        self.assertTrue(any(body and body.get('previousJobId') == 'parent' for _, _, body, _ in client.calls))
        with self.assertRaises(RuntimeError):
            WORKER.prepare_previous(FakeClient(forged=True))

    def test_fixture_minio_clients_use_generated_context_identity(self):
        syntax = ast.parse((ROOT / 'benchmarks/full_backend_heap_worker.py').read_text(encoding='utf-8'))
        calls = [node for node in ast.walk(syntax) if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id == 'Minio']
        self.assertEqual(1, len(calls))
        access = next(keyword.value for keyword in calls[0].keywords if keyword.arg == 'access_key')
        self.assertIsInstance(access, ast.Subscript)
        self.assertEqual('minioIdentity', access.slice.value)

    def test_cleanup_refuses_wrong_owner_or_production_network(self):
        identifier = 'a' * 64
        facts = {'Id': identifier, 'Config': {'Labels': {'com.gying.fixture': HOST.KIND, 'com.gying.fixture.run': 'fixture-run'}},
                 'HostConfig': {'Privileged': False, 'PortBindings': {}, 'NetworkMode': 'host'}, 'Mounts': []}
        with patch.object(HOST, 'inspect', return_value=facts):
            with self.assertRaises(RuntimeError):
                HOST.owned(identifier, 'fixture-run')

    def test_unlabelled_native_volume_cannot_be_removed_as_a_fixture(self):
        identifier = 'a' * 64
        facts = {'Id': identifier, 'Config': {'Labels': {'com.gying.fixture': HOST.KIND, 'com.gying.fixture.run': 'fixture-run'}},
                 'HostConfig': {'Privileged': False, 'PortBindings': {}, 'NetworkMode': 'none'}, 'Mounts': [{'Type': 'volume', 'Name': 'protected-volume'}]}
        with patch.object(HOST, 'inspect', return_value=facts), patch.object(HOST, 'call', return_value=b'[{"Labels": {}}]'):
            with self.assertRaises(RuntimeError):
                HOST.owned(identifier, 'fixture-run')
        facts['HostConfig']['NetworkMode'] = 'none'
        facts['Config']['Labels']['com.gying.fixture.run'] = 'other-run'
        with patch.object(HOST, 'inspect', return_value=facts):
            with self.assertRaises(RuntimeError):
                HOST.owned(identifier, 'fixture-run')


if __name__ == '__main__':
    unittest.main()
