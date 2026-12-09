import importlib.util
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch


PATH = Path(__file__).resolve().parents[1] / 'maintenance/runtime_cost_sample.py'
SPEC = importlib.util.spec_from_file_location('runtime_cost_sample', PATH)
SAMPLE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SAMPLE)


class RuntimeCounterBoundaryTest(unittest.TestCase):
    def raw(self):
        return '[cpu.stat]\nusage_usec 1000\nthrottled_usec 0\n[memory.current]\n200\n[memory.peak]\n300\n[memory.events]\noom 0\noom_kill 0\n[memory.stat]\nanon 120\nfile 80\n[io.stat]\n8:0 rbytes=100 wbytes=20 rios=3 wios=1\n9:0 rbytes=50 wbytes=30 rios=2 wios=4\n[process.io]\nsyscr: 1\nsyscw: 2\nrchar: 300\nwchar: 400\nread_bytes: 150\nwrite_bytes: 50\n[process.tasks]\n1 java 20 10\n23 gc-worker 2 1\n[network]\nInter-| Receive | Transmit\nlo: 50 0 0 0 0 0 0 0 60 0 0 0 0 0 0 0\neth0: 10 0 0 0 0 0 0 0 20 0 0 0 0 0 0 0\n'

    def test_network_counts_exclude_loopback_and_memory_separates_file_cache(self):
        result = SAMPLE.parse_counters(self.raw())
        self.assertEqual((10, 20), (result['receiveBytes'], result['transmitBytes']))
        self.assertEqual((50, 60), (result['loopbackReceiveBytes'], result['loopbackTransmitBytes']))
        self.assertEqual((120, 80), (result['anonBytes'], result['fileBytes']))
        self.assertEqual((200, 150, 50), (result['ioBytes'], result['ioReadBytes'], result['ioWriteBytes']))
        self.assertEqual('gc-worker', result['processTasks']['23']['name'])
        self.assertEqual((2, 1), (result['processTasks']['23']['userJiffies'], result['processTasks']['23']['systemJiffies']))

    def test_missing_or_malformed_counters_cannot_be_silently_accepted(self):
        for text in (self.raw().replace('[memory.peak]\n300\n', ''), self.raw().replace('eth0: 10', 'eth0:')):
            with self.assertRaises(ValueError):
                SAMPLE.parse_counters(text)

    def test_window_uses_cumulative_cpu_and_actual_elapsed_time(self):
        before = dict(SAMPLE.parse_counters(self.raw()), monotonic=10)
        after = dict(before, monotonic=20, cpuUsec=1_001_000)
        result = SAMPLE.window(before, after)
        self.assertEqual(1, result['cpuSeconds'])
        self.assertEqual(10, result['cpuPercentOneCore'])
        self.assertTrue(result['zeroNetworkDelta'])
        self.assertEqual(0, result['ioBytes'])
        self.assertEqual(0, result['loopbackBytes'])

    def test_counter_or_clock_resets_invalidate_the_window(self):
        before = dict(SAMPLE.parse_counters(self.raw()), monotonic=10)
        for changed in ({'monotonic': 10}, {'cpuUsec': 0}, {'receiveBytes': 0}, {'transmitBytes': 0}):
            observed = dict(before)
            observed.update(changed)
            observed['monotonic'] = 20 if 'monotonic' not in changed else changed['monotonic']
            with self.assertRaises(ValueError):
                SAMPLE.window(before, observed)

    def test_missing_threads_duplicate_sections_and_missing_process_fields_are_errors(self):
        for text in (self.raw().replace('1 java 20 10\n23 gc-worker 2 1\n', ''),
                     self.raw() + '[cpu.stat]\nusage_usec 10\n', self.raw().replace('syscr: 1\n', ''),
                     self.raw().replace('anon 120\n', '')):
            with self.assertRaises(ValueError):
                SAMPLE.parse_counters(text)

    def test_loopback_and_process_counter_resets_invalidate_the_window(self):
        before = dict(SAMPLE.parse_counters(self.raw()), monotonic=10)
        for changed in ({'loopbackReceiveBytes': 0}, {'processIo': dict(before['processIo'], syscr=0)}):
            with self.assertRaises(ValueError):
                SAMPLE.window(before, dict(before, monotonic=20, **changed))

    def test_cancelled_write_bytes_may_be_signed_but_normal_io_cannot(self):
        counters = SAMPLE.parse_counters(self.raw().replace('[process.tasks]', 'cancelled_write_bytes: -10\n[process.tasks]'))
        self.assertEqual(-10, counters['processIo']['cancelled_write_bytes'])
        with self.assertRaises(ValueError):
            SAMPLE.parse_counters(self.raw().replace('read_bytes: 150', 'read_bytes: -1'))

    def test_thread_delta_skips_reset_and_aggregates_stable_names(self):
        before = SAMPLE.parse_counters(self.raw())
        after = SAMPLE.parse_counters(self.raw().replace('1 java 20 10', '1 java 25 12').replace('23 gc-worker 2 1', '23 gc-worker 0 1'))
        self.assertEqual([{'name': 'java', 'cpuJiffies': 7}], SAMPLE.thread_cpu_deltas([before, after]))

    def test_interrupted_run_keeps_a_non_success_receipt_and_source(self):
        with tempfile.TemporaryDirectory() as directory:
            parent = Path(directory)
            output = parent / 'run'
            arguments = ['runtime_cost_sample.py', '--output', str(output), '--duration', '60', '--interval', '15', '--containers', 'minio-server']
            with patch.object(sys, 'argv', arguments), patch.object(sys, 'stdout', io.StringIO()), \
                    patch.object(SAMPLE, 'identities', return_value={'minio-server': {'id': 'fixture-id'}}), \
                    patch.object(SAMPLE, 'command', side_effect=[str(parent / 'repo'), self.raw()]), \
                    patch.object(SAMPLE.time, 'sleep', side_effect=KeyboardInterrupt):
                with self.assertRaises(KeyboardInterrupt):
                    SAMPLE.main()
            receipt = json.loads((output / 'result.json').read_text())
            self.assertIs(False, receipt['complete'])
            self.assertEqual('KeyboardInterrupt', receipt['failureType'])
            self.assertEqual(1, receipt['samples'])
            self.assertTrue((output / 'sampler-source.py').is_file())

    def test_summary_failure_cannot_return_a_successful_receipt_or_exit(self):
        with tempfile.TemporaryDirectory() as directory:
            parent, output = Path(directory), Path(directory) / 'run'
            arguments = ['runtime_cost_sample.py', '--output', str(output), '--duration', '60', '--interval', '15', '--containers', 'minio-server']
            with patch.object(sys, 'argv', arguments), patch.object(sys, 'stdout', io.StringIO()), \
                    patch.object(SAMPLE, 'identities', return_value={'minio-server': {'id': 'fixture-id'}}), \
                    patch.object(SAMPLE, 'command', side_effect=[str(parent / 'repo'), self.raw()]), \
                    patch.object(SAMPLE.time, 'monotonic', side_effect=[0, 60, 60, 61]), \
                    patch.object(SAMPLE, 'summarize', side_effect=ValueError):
                with self.assertRaises(RuntimeError):
                    SAMPLE.main()
            receipt = json.loads((output / 'result.json').read_text())
            self.assertIs(False, receipt['complete'])
            self.assertEqual('ValueError', receipt['summaryFailureType'])


if __name__ == '__main__':
    unittest.main()
