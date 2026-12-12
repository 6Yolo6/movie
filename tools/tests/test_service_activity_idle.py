import copy
import gzip
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

from crawler.service_activity import ActivityMonitor
from tools.maintenance import service_activity_idle as IDLE


def row(uptime=0, phase='sample', generation='a' * 32):
    monitor = ActivityMonitor(True, emit=lambda value: None, clock=lambda: 0, wall=lambda: 0)
    result = monitor.snapshot(phase)
    result.update(generation=generation, uptimeNs=uptime, epochMs=uptime // 1000000)
    return result


def raw(rows):
    return b''.join((json.dumps(value, separators=(',', ':')) + '\n').encode() for value in rows)


def analysis(rows):
    return IDLE.analyze(IDLE.decode(raw(rows)))


class ActivityIdleTest(unittest.TestCase):
    def test_contiguous_idle_minutes_merge_and_retain_exact_snapshot_bytes(self):
        rows = [row(number * 60 * 10 ** 9, 'start' if number == 0 else 'stop' if number == 20 else 'sample') for number in range(21)]
        report, archive = analysis(rows)
        self.assertEqual(1200 * 10 ** 9, report['quiescentNs'])
        self.assertEqual(1, len(report['quiescentRuns']))
        self.assertEqual([], report['unknownIntervals'])
        self.assertEqual(raw(rows), gzip.decompress(archive))
        self.assertEqual(hashlib.sha256(raw(rows)).hexdigest(), report['snapshotSha256'])
        self.assertEqual([1, 1, 0], [item['episodes'] for item in report['opportunities']])
        self.assertEqual([900, 300, 0], [item['quiescentAfterGraceNs'] // 10 ** 9 for item in report['opportunities']])
        self.assertFalse(report['canAuthorizeServiceStop'])
        self.assertFalse(report['netResourceSavingsProven'])

    def test_request_inside_one_bucket_is_not_promoted_to_an_exact_idle_duration(self):
        monitor = ActivityMonitor(True, emit=lambda value: None, clock=lambda: 0, wall=lambda: 0)
        first = monitor.snapshot('start')
        monitor.finish(monitor.begin('GET', 'movie'), 200)
        second = monitor.snapshot('sample')
        second.update(uptimeNs=60 * 10 ** 9)
        third = copy.deepcopy(second)
        third.update(uptimeNs=120 * 10 ** 9, phase='stop')
        report, _ = analysis([first, second, third])
        self.assertEqual(60 * 10 ** 9, report['quiescentNs'])
        self.assertEqual(60 * 10 ** 9, report['windows'][0]['occupiedOrUnresolvedNs'])

    def test_health_request_or_connection_work_prevents_quiescence(self):
        for route in ('health', 'movie'):
            monitor = ActivityMonitor(True, emit=lambda value: None, clock=lambda: 0, wall=lambda: 0)
            first = monitor.snapshot('start')
            monitor.finish(monitor.begin('GET', route), 200)
            second = monitor.snapshot('stop')
            second.update(uptimeNs=60 * 10 ** 9)
            self.assertEqual(0, analysis([first, second])[0]['quiescentNs'])
        first, second = row(0, 'start'), row(60 * 10 ** 9, 'stop')
        second['connectionBusyNs'] = 1
        self.assertEqual(0, analysis([first, second])[0]['quiescentNs'])

    def test_active_request_or_connection_is_not_idle_even_with_no_union_increment(self):
        for key, peak in (('active', 'peakActive'), ('connections', 'peakConnections')):
            first, second = row(0, 'start'), row(60 * 10 ** 9, 'stop')
            first[key] = first[peak] = second[key] = second[peak] = 1
            self.assertEqual(0, analysis([first, second])[0]['quiescentNs'])

    def test_long_gap_and_output_loss_stay_unknown_and_split_idle_runs(self):
        rows = [row(0, 'start'), row(60 * 10 ** 9), row(240 * 10 ** 9), row(300 * 10 ** 9, 'stop')]
        report, _ = analysis(rows)
        self.assertEqual(120 * 10 ** 9, report['quiescentNs'])
        self.assertEqual(180 * 10 ** 9, report['windows'][0]['unknownGapNs'])
        self.assertEqual(2, len(report['quiescentRuns']))
        rows[1]['emitFailures'] = rows[2]['emitFailures'] = rows[3]['emitFailures'] = 1
        self.assertEqual(0, analysis(rows)[0]['quiescentNs'])

    def test_generation_boundary_is_not_added_to_idle_or_monotonic_duration(self):
        rows = [row(0, 'start'), row(60 * 10 ** 9, 'stop'), row(0, 'start', 'b' * 32), row(60 * 10 ** 9, 'stop', 'b' * 32)]
        report, _ = analysis(rows)
        self.assertEqual(120 * 10 ** 9, report['observedNs'])
        self.assertEqual(2, len(report['quiescentRuns']))
        self.assertEqual('generation_boundary', report['unknownIntervals'][0]['kind'])
        self.assertIsNone(report['unknownIntervals'][0]['durationNs'])

    def test_missing_start_and_live_tail_are_unknown(self):
        report, _ = analysis([row(60 * 10 ** 9), row(120 * 10 ** 9)])
        self.assertEqual({'missing_start', 'unobserved_tail'}, {item['kind'] for item in report['unknownIntervals']})
        self.assertEqual(60 * 10 ** 9, report['observedNs'])

    def test_wall_clock_changes_never_change_monotonic_idle_and_remain_explicit(self):
        first, second = row(0, 'start'), row(60 * 10 ** 9, 'stop')
        second['epochMs'] = 120000
        report, _ = analysis([first, second])
        self.assertEqual(60 * 10 ** 9, report['quiescentNs'])
        self.assertEqual(-60 * 10 ** 9, report['unknownIntervals'][0]['differenceNs'])

    def test_wall_clock_out_and_back_jump_remains_visible_without_changing_idle(self):
        rows = [row(0, 'start'), row(60 * 10 ** 9), row(120 * 10 ** 9, 'stop')]
        rows[1]['epochMs'] = 120000
        report, _ = analysis(rows)
        self.assertEqual(120 * 10 ** 9, report['quiescentNs'])
        self.assertEqual(2, report['wallClockStepDifferences']['intervalsOverOneMillisecond'])
        self.assertEqual(60 * 10 ** 9, report['wallClockStepDifferences']['maximumAbsoluteDifferenceNs'])

    def test_noninteger_schema_boolean_and_hidden_numeric_payloads_are_rejected(self):
        for value in (b'true', b'1.0', b'1.000000000000000000123456789', b'1e0'):
            content = raw([row()]).replace(b'"schema":1', b'"schema":' + value)
            with self.subTest(value=value), self.assertRaises(ValueError):
                list(IDLE.decode(content))

    def test_streamed_stdout_and_stderr_share_one_hard_budget(self):
        command = [sys.executable, '-c', 'import os; os.write(1,b"a"*32); os.write(2,b"b"*32)']
        self.assertEqual(b'a' * 32, IDLE.bounded_output(command, limit=64))
        with self.assertRaises(ValueError):
            IDLE.bounded_output(command, limit=63)
        with self.assertRaises(ValueError):
            IDLE.bounded_output([sys.executable, '-c', 'import os; os.write(1,b"x"*1048576)'], limit=64)

    def test_streamed_command_failure_or_timeout_is_not_a_valid_empty_report(self):
        with self.assertRaises(ValueError):
            IDLE.bounded_output([sys.executable, '-c', 'raise SystemExit(2)'])
        with self.assertRaises(ValueError):
            IDLE.bounded_output([sys.executable, '-c', 'import time; time.sleep(1)'], timeout=.01)

    def test_noncontiguous_generations_and_phase_resets_are_rejected(self):
        with self.assertRaises(ValueError):
            analysis([row(0, 'start'), row(0, 'start', 'b' * 32), row(60 * 10 ** 9, generation='a' * 32)])
        for phase in ('start', 'stop'):
            with self.assertRaises(ValueError):
                analysis([row(0, phase), row(60 * 10 ** 9, 'start')])
        with self.assertRaises(ValueError):
            analysis([row(60 * 10 ** 9), row(30 * 10 ** 9)])

    def test_counter_regressions_and_interval_union_overflow_are_rejected(self):
        for name in ('busyNs', 'connectionBusyNs', 'emitFailures', 'peakActive', 'peakConnections'):
            first, second = row(60 * 10 ** 9), row(120 * 10 ** 9)
            first[name] = 1
            with self.assertRaises(ValueError):
                analysis([first, second])
        first, second = row(60 * 10 ** 9), row(120 * 10 ** 9)
        second['busyNs'] = 90 * 10 ** 9
        with self.assertRaises(ValueError):
            analysis([first, second])

    def test_dynamic_labels_secrets_duplicate_keys_nonfinite_and_oversized_counters_fail_closed(self):
        changed = row()
        changed['cookie'] = 'fixture-private'
        with self.assertRaises(ValueError):
            analysis([changed, row(60 * 10 ** 9)])
        for content in (b'{"event":"service_activity","event":"service_activity"}',
                raw([row()]).replace(b'"busyNs":0', b'"busyNs":NaN'),
                raw([row()]).replace(b'"uptimeNs":0', b'"uptimeNs":1234567890123456789012')):
            with self.assertRaises(ValueError):
                list(IDLE.decode(content))

    def test_non_allowlisted_business_lines_are_never_retained(self):
        content = b'private business body\n' + raw([row(0, 'start'), row(60 * 10 ** 9, 'stop')])
        report, archive = IDLE.analyze(IDLE.decode(content))
        self.assertEqual(2, report['snapshots'])
        self.assertNotIn(b'private business body', gzip.decompress(archive))

    def test_snapshot_and_output_budgets_are_enforced_without_truncating_coverage(self):
        rows = [row(0, 'start'), row(60 * 10 ** 9, 'stop')]
        for constant in ('MAX_LOG_BYTES', 'MAX_ROWS', 'MAX_ROW_BYTES', 'MAX_OUTPUT_BYTES', 'MAX_ARCHIVE_BYTES'):
            with mock.patch.object(IDLE, constant, 1), self.assertRaises(ValueError):
                analysis(rows)
        with self.assertRaises(ValueError):
            analysis([row()])

    def test_default_plan_does_not_read_docker_or_create_files(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory).resolve() / 'idle.json'
            with mock.patch('sys.argv', ['idle', '--output', str(output)]), mock.patch.object(IDLE, 'identity') as identity:
                self.assertEqual(0, IDLE.main())
            identity.assert_not_called()
            self.assertFalse(output.exists())


if __name__ == '__main__':
    unittest.main()
