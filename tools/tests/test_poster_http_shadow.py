import hashlib
import importlib.util
from pathlib import Path
import unittest


PATH = Path(__file__).resolve().parents[1] / 'maintenance/poster_http_shadow.py'
SPEC = importlib.util.spec_from_file_location('poster_http_shadow', PATH)
SHADOW = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SHADOW)


class PosterShadowBoundaryTest(unittest.TestCase):
    def rows(self):
        return [{'key': namespace + '/fixture-' + str(index) + '/poster.jpg', 'bytes': (index + 1) * 100}
                for namespace in ('mv', 'tv', 'ac', 'tmdb', 'manual') for index in range(16)]

    def test_sample_is_deterministic_and_retains_namespaces_and_size_extremes(self):
        rows = self.rows()
        selected = SHADOW.choose_samples(rows, 40)
        self.assertEqual(selected, SHADOW.choose_samples(list(reversed(rows)), 40))
        self.assertEqual(40, len(selected))
        self.assertEqual(40, len({row['key'] for row in selected}))
        for namespace in ('mv', 'tv', 'ac', 'tmdb', 'manual'):
            values = [row['bytes'] for row in selected if row['key'].startswith(namespace + '/')]
            self.assertIn(100, values)
            self.assertIn(1600, values)

    def test_private_traversal_non_image_and_oversized_objects_never_enter_requests(self):
        unsafe = [{'key': key, 'bytes': 100} for key in ('private/secret.jpg', 'mv/../secret.jpg', 'mv/fixture/data.txt', 'https://other/poster.jpg')]
        unsafe.append({'key': 'mv/oversized.jpg', 'bytes': 3 * 1024 * 1024})
        selected = SHADOW.choose_samples(self.rows() + unsafe, 40)
        self.assertFalse(any(row in unsafe for row in selected))

    def test_total_byte_and_request_budgets_are_enforced(self):
        with self.assertRaises(ValueError):
            SHADOW.choose_samples(self.rows(), 81)
        with self.assertRaises(ValueError):
            SHADOW.choose_samples([{'key': 'mv/' + str(index) + '.jpg', 'bytes': 2 * 1024 * 1024} for index in range(40)], 40)

    def test_body_mime_and_etag_mismatches_are_rejected(self):
        row = {'key': 'mv/fixture/poster.jpg', 'bytes': 5, 'sha256': hashlib.sha256(b'image').hexdigest(),
               'representation': {'etag': 'source-etag', 'contentType': 'image/jpeg'}}
        response = {'status': 200, 'headers': {'etag': '"source-etag"', 'content-type': 'image/jpeg'}, 'body': b'image'}
        SHADOW.assert_image(response, row)
        for changed in ({'body': b'wrong'}, {'status': 503}, {'headers': dict(response['headers'], etag='"other"')},
                        {'headers': dict(response['headers'], **{'content-type': 'text/html'})}):
            with self.assertRaises(RuntimeError):
                SHADOW.assert_image(dict(response, **changed), row)

    def test_head_never_accepts_a_body_or_incorrect_length(self):
        row = {'bytes': 5, 'representation': {'etag': 'source-etag', 'contentType': 'image/jpeg'}}
        response = {'status': 200, 'headers': {'etag': '"source-etag"', 'content-type': 'image/jpeg', 'content-length': '5'}, 'body': b''}
        SHADOW.assert_image(response, row, 'HEAD')
        with self.assertRaises(RuntimeError):
            SHADOW.assert_image(dict(response, body=b'image'), row, 'HEAD')


    def test_range_checks_exact_bytes_content_range_and_length(self):
        row = {'bytes': 5, 'representation': {'etag': 'source-etag', 'contentType': 'image/jpeg'}}
        response = {'status': 206, 'headers': {'etag': '"source-etag"', 'content-type': 'image/jpeg', 'content-range': 'bytes 1-3/5', 'content-length': '3'}, 'body': b'mag'}
        SHADOW.assert_partial_image(response, row, b'image', 1, 3)
        for changed in ({'body': b'bad'}, {'status': 200}, {'headers': dict(response['headers'], **{'content-range': 'bytes 0-2/5'})},
                        {'headers': dict(response['headers'], **{'content-length': '4'})}):
            with self.assertRaises(RuntimeError):
                SHADOW.assert_partial_image(dict(response, **changed), row, b'image', 1, 3)

    def test_conditional_checks_body_and_validator_and_mtime_uses_source_seconds(self):
        row = {'representation': {'etag': 'source-etag', 'modifiedMillis': 1796774400123}}
        response = {'status': 304, 'headers': {'etag': '"source-etag"', 'last-modified': 'Wed, 09 Dec 2026 00:00:00 GMT'}, 'body': b''}
        SHADOW.assert_not_modified(response, row)
        SHADOW.assert_source_mtime(response, row)
        for changed in ({'body': b'bad'}, {'status': 200}, {'headers': dict(response['headers'], etag='"other"')}):
            with self.assertRaises(RuntimeError):
                SHADOW.assert_not_modified(dict(response, **changed), row)
        with self.assertRaises(RuntimeError):
            SHADOW.assert_source_mtime(dict(response, headers=dict(response['headers'], **{'last-modified': 'Wed, 09 Dec 2026 00:00:01 GMT'})), row)

    def test_expanded_batch_budget_is_fixture_only(self):
        SHADOW.validate_workload(80, 13, 2, False)
        for arguments in ((80, 17, 0, False), (80, 0, 0, False), (80, 13, 4, False), (80, 13, 0, True), (80, 1, 1, True)):
            with self.assertRaises(ValueError):
                SHADOW.validate_workload(*arguments)

    def test_cgroup_requires_all_sections_and_preserves_cpu_and_memory_counters(self):
        text = '[cpu.stat]\nusage_usec 1234\nnr_throttled 2\nthrottled_usec 50\n[memory.current]\n100\n[memory.peak]\n200\n[memory.events]\noom_kill 0\n'
        metrics = SHADOW.parse_cgroup(text)
        self.assertEqual(1234, metrics['cpu.stat']['usage_usec'])
        self.assertEqual(2, metrics['cpu.stat']['nr_throttled'])
        self.assertEqual(200, metrics['memory.peak'])
        with self.assertRaises(ValueError):
            SHADOW.parse_cgroup(text.replace('[memory.peak]\n200\n', ''))

    def test_fixture_aliases_never_reuse_live_service_names(self):
        aliases = SHADOW.fixture_aliases('123456789abc')
        self.assertEqual(3, len(set(aliases.values())))
        self.assertTrue(all(value.endswith('-123456789abc') for value in aliases.values()))
        self.assertFalse(set(aliases.values()) & {'minio', 'files', 'proxy'})
        with self.assertRaises(ValueError):
            SHADOW.fixture_aliases('invalid')

    def test_origin_endpoint_is_verified_even_when_bytes_and_etag_match(self):
        response = {'headers': {'x-fixture-upstream': '192.0.2.10:9000'}}
        SHADOW.assert_upstream(response, '192.0.2.10:9000')
        for value in ('192.0.2.11:9000', '', '192.0.2.10:9000, 192.0.2.11:9000'):
            with self.assertRaises(RuntimeError):
                SHADOW.assert_upstream({'headers': {'x-fixture-upstream': value}}, '192.0.2.10:9000')


if __name__ == '__main__':
    unittest.main()
