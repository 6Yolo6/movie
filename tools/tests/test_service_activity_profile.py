import importlib.util
from pathlib import Path
import sys
import unittest
from unittest import mock


MAINTENANCE = Path(__file__).resolve().parents[1] / 'maintenance'
sys.path.insert(0, str(MAINTENANCE))
SPEC = importlib.util.spec_from_file_location('service_activity_profile', MAINTENANCE / 'service_activity_profile.py')
PROFILE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PROFILE)


def report():
    return {'rows': [{'case': str(index), 'count': 2000, 'digest': 'same', 'cpuSeconds': 1.0,
                      'p95Millis': 10, 'memory': {'VmRSS': 1000, 'VmHWM': 2000}} for index in range(4)]}


class ActivityProfileGateTest(unittest.TestCase):
    def test_any_case_regression_rejects_the_pair(self):
        self.assertTrue(PROFILE.compare(report(), report())['passed'])
        for field, value in [('cpuSeconds', 1.06), ('p95Millis', 12.01), ('digest', 'changed')]:
            candidate = report()
            candidate['rows'][2][field] = value
            with self.subTest(field=field):
                self.assertFalse(PROFILE.compare(report(), candidate)['passed'])
        for field, value in [('VmRSS', 1051), ('VmHWM', 2101)]:
            candidate = report()
            candidate['rows'][2]['memory'][field] = value
            with self.subTest(field=field):
                self.assertFalse(PROFILE.compare(report(), candidate)['passed'])

    def test_insufficient_cpu_or_missing_workloads_cannot_pass(self):
        baseline = report()
        baseline['rows'][1]['cpuSeconds'] = .09
        self.assertFalse(PROFILE.compare(baseline, report())['passed'])
        candidate = report()
        candidate['rows'].pop()
        with self.assertRaises(ValueError):
            PROFILE.compare(report(), candidate)

    def test_single_case_comparison_is_supported_for_diagnosis(self):
        one = {'rows': [report()['rows'][0]]}
        self.assertTrue(PROFILE.compare(one, one, 1)['passed'])

    def test_duplicate_roles_are_rejected_before_identity_or_fixture_access(self):
        arguments = ['profile', '--candidate', 'unused.json', '--output', 'unused',
                     '--role', 'publisher', '--role', 'publisher', '--run']
        with mock.patch.object(sys, 'argv', arguments), mock.patch.object(PROFILE, 'identity') as identity:
            with self.assertRaises(ValueError):
                PROFILE.main()
        identity.assert_not_called()


if __name__ == '__main__':
    unittest.main()
