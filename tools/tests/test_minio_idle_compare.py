import gzip
import copy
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

    def scanner_text(self):
        return '\n'.join(name + ' 10' for name in WORKER.SCANNER_METRICS.values())

    def test_scanner_metrics_require_all_unique_finite_integer_counters(self):
        text = self.scanner_text()
        self.assertEqual(dict.fromkeys(WORKER.SCANNER_METRICS, 10), WORKER.parse_scanner_metrics(text))
        self.assertEqual(WORKER.parse_scanner_metrics(text), WORKER.parse_scanner_metrics(text + '\nother_metric{secret="private"} 1'))
        for invalid in [text.split('\n', 1)[1], text + '\n' + text.splitlines()[0],
                        text.replace(' 10', ' NaN'), text.replace(' 10', ' -1'),
                        text.replace(' 10', ' 1.5'), text.replace(' 10', ' 1e10000')]:
            with self.assertRaises(ValueError):
                WORKER.parse_scanner_metrics(invalid)

    def test_startup_missing_counters_are_unknown_not_zero(self):
        text = 'minio_scanner_last_activity_seconds 10\n'
        self.assertEqual({}, WORKER.parse_scanner_metrics(text, require_all=False))
        with self.assertRaises(WORKER.ScannerMetricError):
            WORKER.parse_scanner_metrics(text)
        with self.assertRaises(WORKER.ScannerMetricError):
            WORKER.parse_scanner_metrics('unrelated_metric 1', require_all=False)

    def test_omitted_zero_counters_require_explicit_wire_attestation(self):
        realtime = dict.fromkeys(WORKER.SCANNER_METRICS, 10)
        del realtime['versions']
        explicit = {**realtime, 'versions': 0}
        counters, names = WORKER.merge_explicit_zero_counters(realtime, explicit)
        self.assertEqual(0, counters['versions'])
        self.assertEqual(['versions'], names)
        for invalid in [{}, {**explicit, 'versions': 1}]:
            with self.assertRaises(WORKER.ScannerMetricError):
                WORKER.merge_explicit_zero_counters(realtime, invalid)
        v2_names = {key: value.replace('minio_scanner_', 'minio_node_scanner_') for key, value in WORKER.SCANNER_METRICS.items()}
        text = '\n'.join(value + ' 0' for value in v2_names.values())
        self.assertEqual(dict.fromkeys(WORKER.SCANNER_METRICS, 0), WORKER.parse_scanner_metrics(text, names=v2_names))

    def scanner_snapshot(self):
        return {**dict.fromkeys(WORKER.SCANNER_METRICS, 10), 'cpuSeconds': 1.0,
                'startTicks': 100, 'readBytes': 1000, 'logicalReadBytes': 2000}

    def test_scanner_deltas_reject_restarts_or_backwards_work(self):
        before = self.scanner_snapshot()
        after = {**before, 'cpuSeconds': 1.5, 'objects': 11}
        self.assertEqual(.5, WORKER.scanner_delta(before, after)['cpuSeconds'])
        self.assertEqual(1, WORKER.scanner_delta(before, after)['objects'])
        for field, value in [('startTicks', 101), ('cpuSeconds', .9), ('objects', 9)]:
            with self.assertRaises(ValueError):
                WORKER.scanner_delta(before, {**after, field: value})

    def test_scanner_completion_waits_for_idle_and_exact_completed_work(self):
        before = self.scanner_snapshot()
        active = {**before, 'bucketsStarted': 11, 'cpuSeconds': 1.2}
        after = {**active, 'bucketsFinished': 11, 'cpuSeconds': 1.5}
        clock = {'now': 0.0}
        def sleep(seconds):
            clock['now'] += seconds
        with patch.object(WORKER, 'scanner_snapshot', side_effect=[before, active, after]), \
                patch.object(WORKER.time, 'monotonic', side_effect=lambda: clock['now']), \
                patch.object(WORKER.time, 'sleep', side_effect=sleep), patch('builtins.print'):
            result = WORKER.scan_cycles(1, 60)
        self.assertTrue(result['complete'])
        self.assertEqual(1, result['work']['bucketsFinished'])
        self.assertEqual(.5, result['work']['cpuSeconds'])

    def test_scanner_timeout_is_incomplete_not_zero_work(self):
        active = {**self.scanner_snapshot(), 'bucketsStarted': 11}
        clock = {'now': 0.0}
        def sleep(seconds):
            clock['now'] += seconds
        with patch.object(WORKER, 'scanner_snapshot', side_effect=lambda: dict(active)), \
                patch.object(WORKER.time, 'monotonic', side_effect=lambda: clock['now']), \
                patch.object(WORKER.time, 'sleep', side_effect=sleep), patch('builtins.print'):
            result = WORKER.scan_cycles(1, 60)
        self.assertFalse(result['complete'])
        self.assertIsNone(result['baseline'])
        self.assertEqual('completion-budget-exhausted', result['reason'])
        for cycles, seconds in [(True, 60), (0, 60), (3, 60), (1, 59), (1, 1801)]:
            with self.assertRaises(ValueError):
                WORKER.scan_cycles(cycles, seconds)

    def test_unobservable_warmup_counters_cannot_complete_a_scan(self):
        clock = {'now': 0.0}
        def sleep(seconds):
            clock['now'] += seconds
        error = WORKER.ScannerMetricError({'missingCounters': ['objects']})
        with patch.object(WORKER, 'scanner_snapshot', side_effect=error), \
                patch.object(WORKER.time, 'monotonic', side_effect=lambda: clock['now']), \
                patch.object(WORKER.time, 'sleep', side_effect=sleep):
            result = WORKER.scan_cycles(1, 60)
        self.assertFalse(result['complete'])
        self.assertIsNone(result['baseline'])
        self.assertTrue(all(sample['countersObservable'] is False for sample in result['samples']))

    def test_scan_cpu_ratios_require_matching_work_not_only_cycle_counts(self):
        work = {**dict.fromkeys(WORKER.SCANNER_METRICS, 10), 'cpuSeconds': 1.0}
        runs = [{'mode': 'native', 'scanner': {'complete': True, 'work': dict(work)}},
                {'mode': '9p', 'scanner': {'complete': True, 'work': {**work, 'cpuSeconds': 10.0}}}]
        result = COMPARE.compare_scan_work(runs)
        self.assertTrue(result['comparable'])
        self.assertEqual(10, result['cpuRatio9pOverNative'])
        self.assertFalse(result['migrationAdmitted'])
        changed = copy.deepcopy(runs)
        changed[1]['scanner']['work']['objects'] += 1
        self.assertFalse(COMPARE.compare_scan_work(changed)['comparable'])
        self.assertIsNone(COMPARE.compare_scan_work(changed)['cpuRatio9pOverNative'])
        changed = copy.deepcopy(runs)
        changed[0]['scanner']['work']['cpuSeconds'] = .01
        self.assertIsNone(COMPARE.compare_scan_work(changed)['cpuRatio9pOverNative'])
        self.assertFalse(COMPARE.compare_scan_work(runs + [runs[0]])['comparable'])


if __name__ == '__main__':
    unittest.main()
