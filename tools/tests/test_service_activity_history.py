import contextlib
import copy
import datetime as dt
from decimal import Decimal
import io
import json
import math
from pathlib import Path
import stat
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

from tools.maintenance import service_activity_history as HISTORY
from tools.maintenance import service_activity_report as REPORT


EPOCH_MS = 1796901112000


def endpoint(generation, elapsed, busy, requests, phase='sample', offset=0):
    counters = {name: 0 for name in REPORT.COUNTERS}
    counters.update(started=requests, finished=requests, complete=requests,
                    peak=1 if requests else 0)
    counters['2xx'] = requests
    return {'event': 'service_activity', 'schema': 1, 'service': 'source', 'generation': generation,
            'phase': phase, 'epochMs': EPOCH_MS + int((elapsed + offset) * 1000),
            'uptimeNs': int(elapsed * 10 ** 9), 'busyNs': int(busy * 10 ** 9),
            'connectionBusyNs': int(busy * 10 ** 9), 'active': 0, 'peakActive': 1 if requests else 0,
            'connections': 0, 'peakConnections': 0, 'emitFailures': 0, 'requests': {'GET:recent': counters}}


def receipt(start=0, end=120, first_busy=0, last_busy=20, first_requests=0, last_requests=4,
            generation='1' * 32, offset=0, stop=False):
    first = endpoint(generation, start, first_busy, first_requests,
                     phase='start' if start == 0 else 'sample', offset=offset)
    last = endpoint(generation, end, last_busy, last_requests, phase='stop' if stop else 'sample', offset=offset)
    result = REPORT.summarize([first, last])
    window = result['windows'][0]
    window['snapshots'] = max(2, math.ceil((end - start) / 60) + 1)
    window['maxSummaryGapSeconds'] = min(60, end - start)
    result['completeSevenDays'] = end - start >= 7 * 86400 and start == 0
    started = dt.datetime.fromtimestamp((EPOCH_MS + offset * 1000) / 1000, dt.timezone.utc).isoformat()
    return {'container': 'a' * 64, 'image': 'sha256:' + 'b' * 64, 'startedAt': started,
            'collectedAt': '2026-12-31T00:00:00+00:00', **result}


class ActivityHistoryAccountingTest(unittest.TestCase):
    def test_same_origin_receipts_are_not_added_twice(self):
        first = receipt()
        second = receipt(end=240, last_busy=40, last_requests=7)
        original = copy.deepcopy([first, second])
        result = HISTORY.merge_reports([second, first, copy.deepcopy(first)])
        self.assertEqual(240, result['accounted']['observedSeconds'])
        self.assertEqual(40, result['accounted']['businessBusySeconds'])
        self.assertEqual(7, result['accounted']['requestStarts'])
        self.assertEqual(5, result['generations'][0]['maxSnapshotsInOneReceipt'])
        self.assertEqual(original, [first, second])

    def test_overlapping_origins_extend_using_retained_endpoints(self):
        first = receipt()
        second = receipt(start=60, end=180, first_busy=10, last_busy=30, first_requests=2, last_requests=6)
        result = HISTORY.merge_reports([first, second])
        self.assertEqual(180, result['accounted']['observedSeconds'])
        self.assertEqual(30, result['accounted']['businessBusySeconds'])
        self.assertEqual(6, result['accounted']['requestStarts'])
        self.assertEqual(1, len(result['generations'][0]['accountingSegments']))

    def test_unobserved_same_generation_work_is_not_counted_or_called_idle(self):
        first = receipt(end=60, last_busy=10, last_requests=2)
        second = receipt(start=120, end=180, first_busy=15, last_busy=20, first_requests=3, last_requests=4)
        result = HISTORY.merge_reports([first, second])
        self.assertEqual(120, result['accounted']['observedSeconds'])
        self.assertEqual(15, result['accounted']['businessBusySeconds'])
        self.assertEqual(3, result['accounted']['requestStarts'])
        self.assertEqual(2, len(result['generations'][0]['accountingSegments']))
        self.assertTrue(any('same_generation_boundary' in item['kind'] for item in result['unknownIntervals']))
        self.assertTrue(all(item['businessWork'] == 'unknown' for item in result['unknownIntervals']))
        self.assertNotIn('idleSeconds', json.dumps(result, default=HISTORY.json_number))

    def test_partial_generation_does_not_recover_its_unretained_prefix(self):
        result = HISTORY.merge_reports([receipt(start=60, end=120, first_busy=10, last_busy=20,
                                               first_requests=2, last_requests=5)])
        self.assertEqual(60, result['accounted']['observedSeconds'])
        self.assertEqual(10, result['accounted']['businessBusySeconds'])
        self.assertEqual(3, result['accounted']['requestStarts'])
        self.assertIn('missing_start', {item['kind'] for item in result['unknownIntervals']})
        self.assertIn('missing_stop_or_unobserved_tail', {item['kind'] for item in result['unknownIntervals']})

    def test_rounding_uncertain_touch_requires_matching_counter_origin(self):
        first = receipt(end=60, last_busy=10, last_requests=2)
        second = receipt(start=60, end=120, first_busy=10, last_busy=20, first_requests=2, last_requests=4)
        result = HISTORY.merge_reports([first, second])
        self.assertEqual(120, result['accounted']['observedSeconds'])
        self.assertEqual(4, result['accounted']['requestStarts'])
        self.assertIn('rounding_uncertain_same_generation_boundary', {item['kind'] for item in result['unknownIntervals']})
        second = receipt(start=60, end=120, first_busy=10, last_busy=20, first_requests=1, last_requests=4)
        with self.assertRaisesRegex(ValueError, 'rounding-uncertain'):
            HISTORY.merge_reports([first, second])

    def test_cross_generation_gap_remains_unknown_even_after_stop(self):
        first = receipt(stop=True)
        second = receipt(end=60, last_busy=5, last_requests=1, generation='2' * 32, offset=180)
        result = HISTORY.merge_reports([second, first])
        self.assertEqual(180, result['accounted']['observedSeconds'])
        gap = next(item for item in result['unknownIntervals'] if item['kind'] == 'unobserved_cross_generation_boundary')
        self.assertEqual(60, gap['wallGapSeconds'])
        self.assertEqual('unknown', gap['businessWork'])
        self.assertFalse(result['canAuthorizeServiceStop'])

    def test_overlapping_generations_are_not_claimed_as_global_busy_union(self):
        result = HISTORY.merge_reports([receipt(stop=True), receipt(generation='2' * 32, offset=60)])
        self.assertEqual(240, result['accounted']['observedSeconds'])
        self.assertEqual(180, result['calendarSpanSeconds'])
        gap = next(item for item in result['unknownIntervals'] if 'cross_generation' in item['kind'])
        self.assertEqual(-60, gap['wallGapSeconds'])
        self.assertTrue(any('not global busy time' in text for text in result['limitations']))

    def test_seven_day_calendar_span_is_not_complete_coverage(self):
        result = HISTORY.merge_reports([receipt(end=60, last_busy=1, last_requests=1),
                                        receipt(end=60, last_busy=1, last_requests=1,
                                                generation='2' * 32, offset=8 * 86400)])
        self.assertTrue(result['calendarSpanReachesSevenDays'])
        self.assertEqual(120, result['accounted']['observedSeconds'])
        self.assertNotIn('completeSevenDays', result)
        self.assertFalse(result['canAuthorizeServiceStop'])

    def test_legacy_single_generation_flag_is_unchanged_and_not_a_stop_gate(self):
        report = receipt(end=7 * 86400)
        original = copy.deepcopy(report)
        self.assertTrue(report['completeSevenDays'])
        result = HISTORY.merge_reports([report])
        self.assertEqual(original, report)
        self.assertNotIn('completeSevenDays', result)
        self.assertFalse(result['canAuthorizeServiceStop'])
        report['completeSevenDays'] = False
        with self.assertRaisesRegex(ValueError, 'Legacy'):
            HISTORY.merge_reports([report])

    def test_summary_loss_and_large_gap_do_not_erase_cumulative_accounting(self):
        report = receipt()
        window = report['windows'][0]
        window['latest']['emitFailures'] = window['emitFailures'] = 2
        window['snapshots'] = 2
        window['maxSummaryGapSeconds'] = 120
        result = HISTORY.merge_reports([report])
        self.assertEqual(20, result['accounted']['businessBusySeconds'])
        kinds = {item['kind'] for item in result['unknownIntervals']}
        self.assertIn('summary_loss_location_unknown', kinds)
        self.assertIn('summary_gap_location_unknown', kinds)

    def test_wall_clock_drift_is_not_substituted_for_monotonic_time(self):
        report = receipt()
        report['windows'][0]['latest']['epochMs'] += 7000
        report['windows'][0]['endEpochMs'] += 7000
        result = HISTORY.merge_reports([report])
        self.assertEqual(120, result['accounted']['observedSeconds'])
        self.assertEqual(127, result['calendarSpanSeconds'])
        drift = next(item for item in result['unknownIntervals'] if item['kind'] == 'wall_clock_and_monotonic_duration_differ')
        self.assertEqual(7, drift['maxDifferenceSeconds'])

    def test_cumulative_busy_request_peak_and_emit_counters_cannot_roll_back(self):
        pairs = [(receipt(), receipt(end=240, last_busy=10, last_requests=6)),
                 (receipt(), receipt(end=240, last_busy=30, last_requests=2))]
        first, second = receipt(), receipt(end=240, last_busy=30, last_requests=6)
        first['windows'][0]['latest']['peakActive'] = 2
        pairs.append((first, second))
        first, second = receipt(), receipt(end=240, last_busy=30, last_requests=6)
        first['windows'][0]['latest']['emitFailures'] = first['windows'][0]['emitFailures'] = 1
        pairs.append((first, second))
        for reports in pairs:
            with self.subTest(reports=reports):
                with self.assertRaisesRegex(ValueError, 'backwards'):
                    HISTORY.merge_reports(reports)

    def test_busy_union_cannot_grow_faster_than_endpoint_time(self):
        with self.assertRaisesRegex(ValueError, 'faster'):
            HISTORY.merge_reports([receipt(end=30, last_busy=0), receipt(end=40, last_busy=15)])

    def test_identity_changes_are_rejected_for_the_same_generation(self):
        for name, value in (('container', 'c' * 64), ('image', 'sha256:' + 'd' * 64)):
            with self.subTest(field=name):
                first, second = receipt(), receipt(end=240, last_busy=40, last_requests=7)
                second[name] = value
                with self.assertRaisesRegex(ValueError, 'identity changed'):
                    HISTORY.merge_reports([first, second])

    def test_restart_collection_can_retain_both_old_and_new_generations(self):
        first = receipt()
        older = receipt(end=180, last_busy=30, last_requests=6, stop=True)
        newer = receipt(end=60, last_busy=5, last_requests=1, generation='2' * 32, offset=180)
        later = dict(older, startedAt=newer['startedAt'], windows=older['windows'] + newer['windows'])
        result = HISTORY.merge_reports([first, later])
        self.assertEqual(240, result['accounted']['observedSeconds'])
        self.assertEqual(7, result['accounted']['requestStarts'])
        self.assertEqual([first['startedAt'], later['startedAt']], result['generations'][0]['containerStartedAtContexts'])
        self.assertIn('collection_restart_context_changed', {item['kind'] for item in result['unknownIntervals']})
        self.assertFalse(result['canAuthorizeServiceStop'])
        later['startedAt'] = 'fixture-invalid-time'
        with self.assertRaisesRegex(ValueError, 'timestamps'):
            HISTORY.merge_reports([first, later])

    def test_conflicting_origins_and_equal_time_endpoints_are_rejected(self):
        first = receipt()
        for field, value in (('requestStarts', 6), ('businessBusySeconds', 39)):
            second = receipt(end=240, last_busy=40, last_requests=7)
            second['windows'][0][field] = value
            if field == 'businessBusySeconds':
                second['windows'][0]['businessBusyFraction'] = value / 240
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, 'shared window origin'):
                HISTORY.merge_reports([first, second])
        second = receipt(last_busy=21)
        with self.assertRaisesRegex(ValueError, 'same monotonic time'):
            HISTORY.merge_reports([first, second])

    def test_time_phase_and_counter_schema_conflicts_are_rejected(self):
        changes = [('endEpochMs', EPOCH_MS + 120001), ('includesStop', True),
                   ('activeAtEnd', 1), ('startEpochMs', EPOCH_MS + 130000), ('snapshots', 0)]
        for name, value in changes:
            with self.subTest(field=name):
                report = receipt()
                report['windows'][0][name] = value
                with self.assertRaises(ValueError):
                    HISTORY.merge_reports([report])
        report = receipt()
        report['windows'][0]['latest']['requests']['GET:recent']['finished'] += 1
        with self.assertRaisesRegex(ValueError, 'endpoint'):
            HISTORY.merge_reports([report])

    def test_a_generation_cannot_have_conflicting_start_origins(self):
        first, second = receipt(), receipt(end=240, last_busy=40, last_requests=7)
        second['windows'][0]['startEpochMs'] += 1
        with self.assertRaisesRegex(ValueError, 'generation start'):
            HISTORY.merge_reports([first, second])

    def test_nested_request_counters_obey_the_same_integer_bound(self):
        report = receipt()
        row = report['windows'][0]['latest']['requests']['GET:recent']
        row['durationNs'] = row['maxDurationNs'] = HISTORY.MAX_COUNTER + 1
        with self.assertRaisesRegex(ValueError, 'fixed bound'):
            HISTORY.merge_reports([report])

    def test_negative_nonfinite_and_excessively_precise_seconds_are_rejected(self):
        for value in (-1, float('nan'), float('inf'), Decimal('1e-1000'), True, '120'):
            with self.subTest(value=value):
                report = receipt()
                report['windows'][0]['observedSeconds'] = value
                with self.assertRaises(ValueError):
                    HISTORY.merge_reports([report])

    def test_docker_nanosecond_timestamp_uses_only_wall_clock_microseconds(self):
        self.assertEqual(Decimal('1796901111.768134'), HISTORY.timestamp('2026-12-10T11:11:51.768134329Z'))
        self.assertEqual(Decimal('1796901111.1'), HISTORY.timestamp('2026-12-10T11:11:51.1Z'))
        report = receipt()
        report['startedAt'] = '2026-12-10T11:11:51.768134329Z'
        self.assertEqual(4, HISTORY.merge_reports([report])['accounted']['requestStarts'])

    def test_invalid_first_aggregate_and_singleton_intervals_are_rejected(self):
        report = receipt()
        report['windows'][0]['requestStarts'] = 5
        with self.assertRaises(ValueError):
            HISTORY.merge_reports([report])
        report = receipt()
        report['windows'][0]['snapshots'] = 1
        with self.assertRaisesRegex(ValueError, 'singleton'):
            HISTORY.merge_reports([report])
        single = REPORT.summarize([endpoint('1' * 32, 0, 0, 0, phase='start')])
        report = dict(receipt(), **single)
        result = HISTORY.merge_reports([report])
        self.assertIsNone(result['accounted']['businessBusyFractionOfAccountedTime'])

    def test_unknown_fields_and_dynamic_route_labels_are_rejected(self):
        report = receipt()
        report['cookie'] = 'fixture-private'
        with self.assertRaises(ValueError):
            HISTORY.merge_reports([report])
        report = receipt()
        rows = report['windows'][0]['latest']['requests']
        rows['GET:/private'] = rows.pop('GET:recent')
        with self.assertRaises(ValueError):
            HISTORY.merge_reports([report])

    def test_report_and_window_counts_are_bounded(self):
        with self.assertRaises(ValueError):
            HISTORY.merge_reports([])
        with self.assertRaises(ValueError):
            HISTORY.merge_reports([receipt()] * (HISTORY.MAX_FILES + 1))
        with mock.patch.object(HISTORY, 'MAX_WINDOWS', 1), self.assertRaises(ValueError):
            HISTORY.merge_reports([receipt(), receipt()])


class ActivityHistoryFilesTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='gying-activity-history-test-')
        self.root = Path(self.temporary.name).resolve()
        self.addCleanup(self.temporary.cleanup)
        self.raw = (json.dumps(receipt(), separators=(',', ':')) + '\n').encode()
        (self.root / 'first.json').write_bytes(self.raw)

    def run_main(self, *extra):
        arguments = ['history', '--input-root', str(self.root), '--input', 'first.json', '--output', 'history.json', *extra]
        with mock.patch('sys.argv', arguments), contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            try:
                return HISTORY.main()
            except SystemExit as error:
                return error.code

    def test_cli_uses_only_explicit_files_and_does_not_touch_docker_or_other_logs(self):
        (self.root / 'private.log').write_text('fixture-private', encoding='utf-8')
        with mock.patch.object(REPORT, 'collect') as collect, mock.patch.object(REPORT.subprocess, 'run') as run:
            self.assertEqual(0, self.run_main())
            collect.assert_not_called()
            run.assert_not_called()
        result = json.loads((self.root / 'history.json').read_text(encoding='utf-8'))
        self.assertEqual(4, result['accounted']['requestStarts'])
        self.assertFalse(result['inputs'][0]['legacySingleGenerationSevenDays'])
        self.assertEqual(self.raw, (self.root / 'first.json').read_bytes())
        self.assertNotIn('fixture-private', (self.root / 'history.json').read_text())
        self.assertEqual(2, self.run_main())

    def test_output_cannot_replace_any_input_or_existing_file(self):
        self.assertEqual(2, self.run_main('--output', 'FIRST.json'))
        self.assertEqual(self.raw, (self.root / 'first.json').read_bytes())
        (self.root / 'history.json').write_text('retained', encoding='utf-8')
        self.assertEqual(2, self.run_main())
        self.assertEqual('retained', (self.root / 'history.json').read_text())

    def test_path_escape_absolute_names_and_windows_device_or_stream_names_are_rejected(self):
        for name in ('../first.json', r'..\first.json', str(self.root / 'first.json'),
                     'C:\\first.json', 'first.json:stream', 'NUL.json', 'CON.fixture.json', '.json'):
            with self.subTest(name=name), self.assertRaises(ValueError):
                HISTORY.load_reports(self.root, [name])
        with self.assertRaises(ValueError):
            HISTORY.check_root(Path('relative'))
        with self.assertRaises(ValueError):
            HISTORY.check_root(Path(__file__).resolve().parents[2])

    def test_links_and_windows_reparse_points_are_rejected_before_reading(self):
        original = Path.lstat
        for mode, attributes in ((stat.S_IFLNK, 0), (stat.S_IFREG, stat.FILE_ATTRIBUTE_REPARSE_POINT)):
            def altered(path, *args, **kwargs):
                if path == self.root / 'first.json':
                    return SimpleNamespace(st_mode=mode, st_file_attributes=attributes)
                return original(path, *args, **kwargs)
            with self.subTest(mode=mode, attributes=attributes), mock.patch.object(Path, 'lstat', altered):
                with self.assertRaisesRegex(ValueError, 'reparse'):
                    HISTORY.load_reports(self.root, ['first.json'])
        def root_reparse(path, *args, **kwargs):
            if path == self.root:
                return SimpleNamespace(st_mode=stat.S_IFDIR, st_file_attributes=stat.FILE_ATTRIBUTE_REPARSE_POINT)
            return original(path, *args, **kwargs)
        with mock.patch.object(Path, 'lstat', root_reparse), self.assertRaisesRegex(ValueError, 'reparse'):
            HISTORY.load_reports(self.root, ['first.json'])

    def test_duplicate_names_and_fixed_file_and_total_byte_limits_are_enforced(self):
        with self.assertRaises(ValueError):
            HISTORY.load_reports(self.root, ['first.json', 'FIRST.json'])
        with self.assertRaises(ValueError):
            HISTORY.load_reports(self.root, ['first.json'] * (HISTORY.MAX_FILES + 1))
        with mock.patch.object(HISTORY, 'MAX_FILE_BYTES', len(self.raw) - 1), self.assertRaises(ValueError):
            HISTORY.load_reports(self.root, ['first.json'])
        (self.root / 'second.json').write_bytes(self.raw)
        with mock.patch.object(HISTORY, 'MAX_TOTAL_BYTES', len(self.raw)), self.assertRaises(ValueError):
            HISTORY.load_reports(self.root, ['first.json', 'second.json'])

    def test_corrupt_nonfinite_duplicate_key_and_oversized_integer_json_leave_no_output(self):
        samples = (b'{', b'[]', b'{"busy":NaN}', b'{"busy":Infinity}', b'{"busy":1,"busy":2}',
                   b'{"busy":1234567890123456789012}', b'\xff')
        for raw in samples:
            with self.subTest(raw=raw):
                (self.root / 'first.json').write_bytes(raw)
                self.assertEqual(2, self.run_main())
                self.assertFalse((self.root / 'history.json').exists())

    def test_manifest_binds_exact_bytes_and_omits_untrusted_limitations(self):
        report = receipt()
        report['limitations'] = ['fixture-private-token']
        (self.root / 'first.json').write_text(json.dumps(report), encoding='utf-8')
        reports, inputs = HISTORY.load_reports(self.root, ['first.json'])
        self.assertEqual(1, len(reports))
        self.assertEqual(HISTORY.hashlib.sha256((self.root / 'first.json').read_bytes()).hexdigest(), inputs[0]['sha256'])
        self.assertEqual(0, self.run_main())
        self.assertNotIn('fixture-private-token', (self.root / 'history.json').read_text())

    def test_output_is_bounded_before_creation(self):
        with mock.patch.object(HISTORY, 'MAX_OUTPUT_BYTES', 1):
            self.assertEqual(2, self.run_main())
        self.assertFalse((self.root / 'history.json').exists())


if __name__ == '__main__':
    unittest.main()
