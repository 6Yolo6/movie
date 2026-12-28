import copy
import io
import json
import unittest
from unittest.mock import patch, MagicMock

from crawler.service_activity import ActivityMonitor
from tools.maintenance import bounded_service_logs as logs
from tools.maintenance import qq_search_timing_report as search
from tools.maintenance import service_activity_report as activity


class LogReadTests(unittest.TestCase):
    def test_bytes_count_even_when_not_a_matching_event(self):
        with patch.object(logs, 'MAX_BYTES', 5):
            self.assertEqual([b'x\n', b'123'], list(logs.bounded_lines(io.BytesIO(b'x\n123'))))
            for data in (b'x\n1234', b'123456', b'\n' * 6):
                with self.assertRaises(ValueError):
                    list(logs.bounded_lines(io.BytesIO(data)))

    def read(self, *, raw=b'x', code=0, restarted=False, limit=2):
        old = ('a', 'b', 'first')
        new = ('a', 'b', 'second') if restarted else old
        proc = MagicMock()
        proc.__enter__.return_value = proc
        proc.stdout = io.BytesIO(raw)
        proc.wait.return_value = code
        with patch.object(logs, 'identity', side_effect=[old, new]), \
                patch.object(logs.subprocess, 'Popen', return_value=proc), \
                patch.object(logs, 'MAX_LINES', limit):
            return logs.read_report('service', search.summarize, window=('start', 'end'))

    def test_no_partial_report_on_restart_failure_or_too_many_lines(self):
        self.assertEqual(0, self.read()['events'])
        for args in ({'code': 1}, {'restarted': True}, {'raw': b'x\ny\nz'}):
            with self.assertRaises((ValueError, RuntimeError)):
                self.read(**args)

    def test_stopped_service_is_rejected_without_logging_docker_output(self):
        stopped = MagicMock(returncode=0, stdout=b'private invalid output')
        with patch.object(logs.subprocess, 'run', return_value=stopped):
            with self.assertRaises(RuntimeError) as error:
                logs.identity('service')
            self.assertNotIn('private', str(error.exception))


class ActivityStreamingTests(unittest.TestCase):
    def setUp(self):
        monitor = ActivityMonitor(True, emit=lambda row: None, clock=lambda: 0)
        monitor.finish(monitor.begin('GET', 'health'), 200)
        self.first = monitor.snapshot('start')

    def row(self, key, t):
        row = copy.deepcopy(self.first)
        row.update(generation=key * 32, phase='sample' if t else 'start',
                   uptimeNs=t * 10**9, busyNs=t * 10**8)
        return row

    def test_interleaving_preserves_endpoints_gap_peak_and_order(self):
        rows = [self.row(key, t) for key, t in [('a', 0), ('b', 5), ('a', 40), ('a', 100), ('b', 130)]]
        raw = [b'not business output\n'] + [json.dumps(r, separators=(',', ':')).encode() + b'\r\n' for r in rows]
        result = activity.summarize(activity.snapshots(iter(raw)))
        self.assertEqual(result, activity.summarize(activity.extract(b''.join(raw))))
        a, b = result['windows']
        self.assertEqual((3, 60, 100, .1), (a['snapshots'], a['maxSummaryGapSeconds'],
                                         a['observedSeconds'], a['businessBusyFraction']))
        self.assertEqual((2, 125, False), (b['snapshots'], b['maxSummaryGapSeconds'], b['includesStart']))
        self.assertEqual(rows[-2:], [a['latest'], b['latest']])

    def test_summary_limit_excludes_line_terminators_only(self):
        raw = json.dumps(self.first, separators=(',', ':')).encode().ljust(65536)
        for ending in (b'', b'\n', b'\r\n'):
            self.assertEqual([self.first], list(activity.snapshots([raw + ending])))
            with self.assertRaises(ValueError):
                list(activity.snapshots([raw + b' ' + ending]))

    def test_empty_iterators_and_intermediate_regressions_fail(self):
        with self.assertRaises(ValueError):
            activity.summarize(iter(()))
        with self.assertRaises(ValueError):
            activity.summarize(self.row('a', i) for i in (0, 20, 19, 45))
        with self.assertRaises(ValueError):
            list(activity.snapshots([b'{"event":"service_activity","private":' + b'x' * 65536]))


class SearchReportTests(unittest.TestCase):
    @staticmethod
    def event(elapsed=10000, status='RESOURCE_SELECTION', stages='resource_discovery=9000, discovery_execute=8000',
              calls='discovery_execute=2, resource_discovery=1'):
        return (f'other fixture QqBotServiceImpl  : event=qq_search_completed status={status} '
                f'elapsed_ms={elapsed} stages_ms={{{stages}}} stage_calls={{{calls}}}\r\n').encode()

    def test_overlap_zero_duration_repeats_and_threshold(self):
        rows = [b'private\n', self.event(), self.event(3, 'MATERIAL_FILTER', '', ''),
                self.event(9999, stages='library_lookup=0', calls='library_lookup=1')]
        result = search.summarize(iter(rows))
        self.assertEqual((3, 20002, 1, 10000), tuple(result[k] for k in
                         ('events', 'elapsedMs', 'atLeast10s', 'atLeast10sMs')))
        bucket = result['stagesByStatus']['RESOURCE_SELECTION']
        self.assertEqual(1, bucket['discovery_execute']['repeatedEvents'])
        self.assertEqual(2, bucket['discovery_execute']['calls'])
        self.assertEqual(0, bucket['library_lookup']['totalMs'])
        self.assertEqual(2, result['byStatus']['RESOURCE_SELECTION']['events'])
        self.assertNotIn('private', json.dumps(result))
        self.assertNotIn('fixture', json.dumps(result))

    def test_unknown_labels_mismatch_and_extra_fields_rejected_without_echo(self):
        for row in [self.event(status='PRIVATE'), self.event(stages='private=1', calls='private=1'),
                    self.event(stages='library_lookup=3, library_lookup=2', calls='library_lookup=1'),
                    self.event(calls=''), self.event(stages='transfer=3', calls='transfer=0'),
                    self.event().strip() + b' private', self.event() * 2, self.event(-1)]:
            with self.assertRaises(ValueError) as error:
                search.summarize([row])
            self.assertNotIn('private', str(error.exception).lower())

    def test_intervals_do_not_silently_cross_a_restart(self):
        times = ['2025-03-01T00:00:00Z', '2025-03-01T00:00:01Z', '2025-03-01T00:00:02Z']
        with patch.object(search, 'read_report', return_value={'startedAt': '2025-03-01T00:00:00.000000001Z'}):
            self.assertEqual(times[1], search.collect(*times[1:])['since'])
            for pair in [times[:2], times[1:][::-1], ['bad', times[1]], [times[1], times[1]]]:
                with self.assertRaises(ValueError):
                    search.collect(*pair)


if __name__ == '__main__':
    unittest.main()
