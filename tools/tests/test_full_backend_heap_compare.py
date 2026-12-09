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
    def rows(self):
        results = []
        for iteration in range(1, 4):
            for mode in ('baseline', 'candidate'):
                results.append({'round': iteration, 'mode': mode, 'complete': True, 'expectedCases': list(WORKER.KINDS),
                                'loads': [{'case': kind, 'samples': 1000, 'successful': 1000, 'failures': 0, 'digest': 'fixture-digest', 'p95Ms': 10, 'backendCpuUsec': 1000} for kind in WORKER.KINDS],
                                'idle': [{'cgroupMemoryBytes': 100 if mode == 'baseline' else 70, 'rssKiB': 100 if mode == 'baseline' else 70}], 'afterLoad': {'cgroupPeakBytes': 200}})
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
