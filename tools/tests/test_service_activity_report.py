import copy
import importlib.util
import json
from pathlib import Path
import unittest

from crawler.service_activity import ActivityMonitor


SPEC = importlib.util.spec_from_file_location('service_activity_report',
        Path(__file__).resolve().parents[1] / 'maintenance/service_activity_report.py')
REPORT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(REPORT)


class ActivityReportTest(unittest.TestCase):
    def sample(self):
        monitor = ActivityMonitor(True, emit=lambda row: None, clock=lambda: 0)
        monitor.finish(monitor.begin('GET', 'health'), 200)
        return monitor.snapshot('start')

    def test_only_allowlisted_summaries_leave_the_log_reader(self):
        row = self.sample()
        raw = 'private business line\n' + json.dumps(row, separators=(',', ':')) + '\n'
        self.assertEqual([row], REPORT.extract(raw.encode()))
        changed = copy.deepcopy(row)
        changed['cookie'] = 'fixture-private'
        with self.assertRaises(ValueError):
            REPORT.validate(changed)
        changed = copy.deepcopy(row)
        changed['requests']['GET:/private'] = changed['requests'].pop('GET:health')
        with self.assertRaises(ValueError):
            REPORT.validate(changed)

    def test_busy_fraction_requires_a_measured_interval(self):
        first = self.sample()
        self.assertIsNone(REPORT.summarize([first])['windows'][0]['businessBusyFraction'])
        last = copy.deepcopy(first)
        last.update(phase='sample', uptimeNs=100, busyNs=25)
        result = REPORT.summarize([first, last])
        self.assertEqual(.25, result['windows'][0]['businessBusyFraction'])
        self.assertFalse(result['completeSevenDays'])

    def test_counter_corruption_and_backwards_snapshots_are_rejected(self):
        first = self.sample()
        changed = copy.deepcopy(first)
        changed['requests']['GET:health']['finished'] += 1
        with self.assertRaises(ValueError):
            REPORT.validate(changed)
        changed = copy.deepcopy(first)
        changed['requests']['GET:health']['started'] = 0
        with self.assertRaises(ValueError):
            REPORT.summarize([first, changed])
        changed = copy.deepcopy(first)
        changed.update(uptimeNs=1, busyNs=2)
        with self.assertRaises(ValueError):
            REPORT.validate(changed)


if __name__ == '__main__':
    unittest.main()
