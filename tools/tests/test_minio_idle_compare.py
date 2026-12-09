import gzip
import importlib.util
import io
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile


PATH = Path(__file__).resolve().parents[1] / 'maintenance/minio_idle_compare.py'
SPEC = importlib.util.spec_from_file_location('minio_idle_compare', PATH)
COMPARE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(COMPARE)
WORKER_SPEC = importlib.util.spec_from_file_location('minio_idle_worker', PATH.parents[1] / 'benchmarks/minio_idle_worker.py')
WORKER = importlib.util.module_from_spec(WORKER_SPEC)
WORKER_SPEC.loader.exec_module(WORKER)


def encoded(value):
    result = bytearray()
    while value > 127:
        result.append((value & 127) | 128)
        value >>= 7
    result.append(value)
    return bytes(result)


def field(number, value):
    if isinstance(value, int):
        return encoded(number << 3) + encoded(value)
    return encoded(number << 3 | 2) + encoded(len(value)) + value


class MinioCpuProfileBoundaryTest(unittest.TestCase):
    def profile(self):
        strings = [b'', b'samples', b'count', b'cpu', b'nanoseconds', b'fixture.leaf', b'fixture.caller']
        types = field(1, field(1, 1) + field(2, 2)) + field(1, field(1, 3) + field(2, 4))
        functions = field(5, field(1, 1) + field(2, 5)) + field(5, field(1, 2) + field(2, 6))
        locations = field(4, field(1, 1) + field(4, field(1, 1))) + field(4, field(1, 2) + field(4, field(1, 2)))
        sample = field(2, field(1, encoded(1) + encoded(2)) + field(2, encoded(2) + encoded(20_000_000)))
        return types + functions + locations + sample + b''.join(field(6, value) for value in strings) + field(10, 1_000_000_000)

    def archive(self, contents):
        target = io.BytesIO()
        with zipfile.ZipFile(target, 'w') as bundle:
            for name, data in contents:
                bundle.writestr(name, data)
        return target.getvalue()

    def test_profile_maps_packed_samples_to_flat_and_inclusive_cpu(self):
        result = COMPARE.profile_summary(self.archive([('fixture/cpu.pprof', gzip.compress(self.profile()))]))
        self.assertEqual(0.02, result['sampledCpuSeconds'])
        self.assertEqual(1, result['durationSeconds'])
        self.assertEqual('fixture.leaf', result['topFlat'][0]['function'])
        self.assertEqual({'fixture.leaf', 'fixture.caller'}, {row['function'] for row in result['topInclusive']})
        self.assertTrue(all(row['samplePercent'] == 100 for row in result['topInclusive']))

    def test_missing_duplicate_or_truncated_profile_is_rejected(self):
        for contents in ([('other.txt', b'bad')], [('cpu-1', self.profile()), ('cpu-2', self.profile())], [('cpu', b'\x32\x10short')]):
            with self.assertRaises(ValueError):
                COMPARE.profile_summary(self.archive(contents))
        for raw in (b'\x80', b'\x00', b'\x0d\x00\x00\x00\x00'):
            with self.assertRaises(ValueError):
                COMPARE.fields(raw)

    def test_cleanup_requires_exact_owned_data_directory(self):
        with tempfile.TemporaryDirectory() as root:
            parent = Path(root)
            target = parent / 'data'
            target.mkdir()
            (target / 'fixture').write_text('fixture-only')
            marker = parent / 'data.owner'
            marker.write_text('other-run')
            with self.assertRaises(RuntimeError):
                COMPARE.remove_owned_directory(target, parent, 'fixture-run')
            self.assertTrue(target.exists())
            marker.write_text('fixture-run')
            COMPARE.remove_owned_directory(target, parent, 'fixture-run')
            self.assertFalse(target.exists())

    def test_full_scale_fixture_enforces_public_unique_keys_and_storage_budget(self):
        rows = [{'key': 'mv/' + str(index) + '.jpg', 'bytes': 100} for index in range(25)]
        self.assertEqual(COMPARE.full_copy_samples(rows), COMPARE.full_copy_samples(list(reversed(rows))))
        for changed in (rows + [rows[0]], [dict(row, key='private/' + str(index) + '.jpg') for index, row in enumerate(rows)],
                        [dict(row, bytes=100 * 1024 * 1024) for row in rows],
                        [dict(row, key='mv/../' + str(index) + '.jpg') for index, row in enumerate(rows)]):
            with self.assertRaises(ValueError):
                COMPARE.full_copy_samples(changed)

    def test_existing_disk_requires_space_for_the_fixed_data_and_diagnostic_budget(self):
        threshold = 2 * 1024 ** 3 + 64 * 1024 * 1024
        COMPARE.ensure_fixture_space(threshold)
        with self.assertRaises(RuntimeError):
            COMPARE.ensure_fixture_space(threshold - 1)

    def test_worker_cannot_profile_production_or_unscoped_network_endpoints(self):
        with patch.dict(os.environ, {'FIXTURE_ENDPOINT': 'fixture-minio-123456789abc:9000'}):
            self.assertEqual('fixture-minio-123456789abc:9000', WORKER.endpoint())
        for value in ('127.0.0.1:9000', 'minio:9000', 'minio-server:9000', 'fixture-minio-123456789abc.other:9000', 'fixture-minio-123456789abc:9001'):
            with patch.dict(os.environ, {'FIXTURE_ENDPOINT': value}):
                with self.assertRaises(ValueError):
                    WORKER.endpoint()
        for duration in (0, 4, 61, 1800):
            with self.assertRaises(ValueError):
                WORKER.profile(duration)


if __name__ == '__main__':
    unittest.main()
