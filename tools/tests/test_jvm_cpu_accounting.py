"""CPU attribution parsing and identity boundaries, without starting a process or workload."""
from pathlib import Path
import sys
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'maintenance'))
from jvm_cpu_accounting import cpu_breakdown, parse_process_cpu, parse_stat


def stat(identifier, name, user=0, system=0, started=10):
    fields = ['S'] + ['0'] * 19
    fields[11], fields[12], fields[19] = str(user), str(system), str(started)
    return str(identifier) + ' (' + name + ') ' + ' '.join(fields)


def snapshot(total, threads):
    return parse_process_cpu('[process]\n' + stat(1, 'java', total) + '\n[threads]\n'
                             + '\n'.join([stat(1, 'java'), *threads]))


class CpuAccountingTest(unittest.TestCase):
    def test_observed_clocks_are_not_compiler_elapsed_time(self):
        before = snapshot(30, [stat(2, 'C2 CompilerThre', 10), stat(3, 'http-nio-8080-e', 15), stat(4, 'GC Thread#0', 5)])
        after = snapshot(100, [stat(2, 'C2 CompilerThre', 30), stat(3, 'http-nio-8080-e', 50), stat(4, 'GC Thread#0', 10)])
        result = cpu_breakdown(before, after, 100)
        self.assertEqual(result['processCpuSeconds'], .7)
        self.assertEqual(result['threadCpuSeconds'], {'compiler': .2, 'http': .35, 'gc': .05, 'vm': 0, 'other': 0})
        self.assertEqual(result['accountingDifferenceSeconds'], .1)
        self.assertEqual(result['matchedThreads'], 4)

    def test_exited_and_new_thread_cpu_is_not_invented(self):
        before = snapshot(10, [stat(2, 'C1 CompilerThre', 10)])
        after = snapshot(40, [stat(3, 'C1 CompilerThre', 20, started=20)])
        result = cpu_breakdown(before, after, 100)
        self.assertEqual(result['threadCpuSeconds']['compiler'], 0)
        self.assertEqual(result['accountingDifferenceSeconds'], .3)
        self.assertEqual(result['unmatchedBeforeThreads'], 1)
        self.assertEqual(result['unmatchedAfterThreads'], 1)

    def test_reused_thread_id_is_not_a_match(self):
        before = snapshot(10, [stat(2, 'C1 CompilerThre', 10)])
        after = snapshot(40, [stat(2, 'C1 CompilerThre', 20, started=20)])
        self.assertEqual(cpu_breakdown(before, after, 100)['matchedThreads'], 1)

    def test_process_restart_and_counter_reset_are_rejected(self):
        before = snapshot(10, [])
        after = snapshot(20, [])
        after['process']['startJiffies'] = 11
        with self.assertRaises(ValueError):
            cpu_breakdown(before, after, 100)
        with self.assertRaises(ValueError):
            cpu_breakdown(before, snapshot(9, []), 100)

    def test_invalid_clock_frequency_is_rejected(self):
        value = snapshot(10, [])
        for clock in (0, -1, 10001, 100.0, True, None):
            with self.subTest(clock=clock), self.assertRaises(ValueError):
                cpu_breakdown(value, value, clock)

    def test_truncated_stat_and_negative_cpu_are_rejected(self):
        for value in ('1 (java) S', stat(1, 'java', -1), stat(1, 'java', started=-1), 'x (java) S'):
            with self.subTest(value=value), self.assertRaises(ValueError):
                parse_stat(value)

    def test_parentheses_do_not_shift_stat_fields_or_expose_names(self):
        result = parse_stat(stat(2, 'private) thread', 7, 3, 11))
        self.assertEqual(result, {'id': '2', 'role': 'other', 'userJiffies': 7, 'systemJiffies': 3, 'startJiffies': 11})

    def test_duplicate_missing_or_unbounded_thread_counters_are_rejected(self):
        for payload in ('[process]\n' + stat(1, 'java') + '\n[threads]\n' + stat(2, 'java'),
                        '[process]\n' + stat(1, 'java') + '\n[threads]\n' + stat(1, 'java') + '\n' + stat(1, 'java'),
                        '[process]\n' + stat(1, 'java') + '\n[threads]\n' + '\n'.join(stat(index, 'java') for index in range(1, 514)),
                        'x' * (256 * 1024 + 1)):
            with self.subTest(length=len(payload)), self.assertRaises(ValueError):
                parse_process_cpu(payload)

    def test_nonatomic_read_difference_is_not_hidden(self):
        before = snapshot(10, [stat(2, 'C2 CompilerThre', 10)])
        after = snapshot(11, [stat(2, 'C2 CompilerThre', 12)])
        self.assertEqual(cpu_breakdown(before, after, 100)['accountingDifferenceSeconds'], -.01)


if __name__ == '__main__':
    unittest.main()
