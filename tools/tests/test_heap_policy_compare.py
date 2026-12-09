import importlib.util
from pathlib import Path
import unittest


SPEC = importlib.util.spec_from_file_location('heap_policy_compare', Path(__file__).resolve().parents[1] / 'maintenance/heap_policy_compare.py')
HEAP = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(HEAP)


class HeapPolicyComparisonTest(unittest.TestCase):
    def metrics(self, latency=100, cpu=100, memory=100):
        return {'baseline': {'activeWorkloadMedianMs': 100, 'activeCpuMedianMsPerRound': 100, 'idleCgroupMemoryMedianAfterPressure': 100},
                'candidate': {'activeWorkloadMedianMs': latency, 'activeCpuMedianMsPerRound': cpu, 'idleCgroupMemoryMedianAfterPressure': memory}}

    def row(self, mode, iteration, latency=100, cpu=100, memory=100):
        return {'mode': mode, 'round': iteration, 'activeWorkload': [{'millis': latency}],
                'beforeActiveWorkload': {'processCpuNanos': 0, 'gcCount': 0, 'gcMillis': 0, 'compilationMillis': 0},
                'afterActiveWorkload': {'processCpuNanos': cpu * 1_000_000, 'gcCount': 0, 'gcMillis': 0, 'compilationMillis': 0},
                'idleAfterPressure': [{'cgroupMemoryBytes': memory}]}

    def test_each_policy_changes_only_its_selected_flags(self):
        for policy in ('free-ratio', 'concurrent-periodic', 'combined'):
            old = HEAP.policy_options('baseline', policy, 60000)
            new = HEAP.policy_options('candidate', policy, 60000)
            self.assertIn('-XX:-G1PeriodicGCInvokesConcurrent', old)
            self.assertEqual(1, sum('G1PeriodicGCInvokesConcurrent' in flag for flag in new))
            self.assertEqual(policy != 'free-ratio', '-XX:+G1PeriodicGCInvokesConcurrent' in new)
            self.assertEqual(policy != 'concurrent-periodic', '-XX:MaxHeapFreeRatio=30' in new)
            self.assertIn('-Xms128m', new)
            self.assertIn('-Xmx512m', new)
            self.assertIn('-XX:G1PeriodicGCInterval=60000', new)

    def test_unbounded_or_unknown_policy_is_rejected(self):
        for mode, policy, interval in (('live', 'combined', 5000), ('candidate', 'other', 5000),
                                       ('baseline', 'free-ratio', 999), ('candidate', 'combined', 60001)):
            with self.assertRaises(ValueError):
                HEAP.policy_options(mode, policy, interval)

    def test_lower_idle_memory_does_not_excuse_latency_or_cpu_regression(self):
        for metrics in (self.metrics(latency=122, memory=50), self.metrics(cpu=106, memory=50)):
            result = HEAP.acceptance(metrics)
            self.assertTrue(result['benefitObserved'])
            self.assertFalse(result['performanceGatePassed'])
            self.assertFalse(result['productionReady'])

    def test_no_benefit_or_higher_memory_does_not_admit_a_candidate(self):
        self.assertFalse(HEAP.acceptance(self.metrics())['benefitObserved'])
        result = HEAP.acceptance(self.metrics(cpu=80, memory=106))
        self.assertFalse(result['performanceGatePassed'])

    def test_latency_threshold_has_absolute_floor_and_relative_bound(self):
        self.assertTrue(HEAP.acceptance(self.metrics(latency=105, memory=70))['performanceGatePassed'])
        self.assertFalse(HEAP.acceptance(self.metrics(latency=105.01, memory=70))['performanceGatePassed'])
        metrics = self.metrics(latency=3, memory=70)
        metrics['baseline']['activeWorkloadMedianMs'] = 1
        self.assertTrue(HEAP.acceptance(metrics)['latencyGatePassed'])

    def test_missing_or_invalid_metrics_are_not_success(self):
        for value in (0, -1, float('nan'), float('inf')):
            with self.assertRaises(ValueError):
                HEAP.acceptance(self.metrics(latency=value))
        metrics = self.metrics()
        metrics['candidate'].pop('activeCpuMedianMsPerRound')
        with self.assertRaises(ValueError):
            HEAP.acceptance(metrics)

    def test_timed_deltas_exclude_digest_and_initialization_work(self):
        row = {'activeWorkload': [{'millis': 4}, {'millis': 4}],
               'beforeActiveWorkload': {'processCpuNanos': 10_000_000, 'gcCount': 10, 'gcMillis': 20, 'compilationMillis': 30},
               'afterActiveWorkload': {'processCpuNanos': 18_000_000, 'gcCount': 11, 'gcMillis': 22, 'compilationMillis': 33},
               'afterAllCatalogFeatures': {'processCpuNanos': 999_000_000, 'gcCount': 99, 'gcMillis': 999, 'compilationMillis': 999}}
        self.assertEqual({'cpuMsPerRound': 4, 'gcCount': 1, 'gcMillis': 2, 'compilationMillis': 3}, HEAP.timed_metrics(row))
        row['afterActiveWorkload']['gcCount'] = 9
        with self.assertRaises(ValueError):
            HEAP.timed_metrics(row)

    def test_paired_gate_does_not_hide_two_cpu_regressions_in_aggregate(self):
        rows = []
        for iteration, old_cpu, new_cpu in ((1, 90, 95), (2, 110, 116), (3, 100, 93)):
            rows += [self.row('baseline', iteration, cpu=old_cpu), self.row('candidate', iteration, cpu=new_cpu, memory=70)]
        self.assertTrue(HEAP.acceptance(self.metrics(cpu=95, memory=70))['performanceGatePassed'])
        result = HEAP.paired_acceptance(rows)
        self.assertEqual(2, result['cpuRegressingPairs'])
        self.assertTrue(result['rejectionConfirmed'])
        self.assertFalse(result['performanceGatePassed'])

    def test_single_unexplained_regression_is_not_admitted(self):
        rows = []
        for iteration in range(1, 4):
            rows += [self.row('baseline', iteration), self.row('candidate', iteration, latency=106 if iteration == 1 else 95, memory=70)]
        result = HEAP.paired_acceptance(rows)
        self.assertEqual(1, result['latencyRegressingPairs'])
        self.assertFalse(result['rejectionConfirmed'])
        self.assertFalse(result['performanceGatePassed'])

    def test_complete_nonregressing_pairs_pass_only_the_offline_gate(self):
        rows = []
        for iteration in range(1, 4):
            rows += [self.row('baseline', iteration), self.row('candidate', iteration, latency=95, cpu=95, memory=70)]
        result = HEAP.paired_acceptance(rows)
        self.assertTrue(result['performanceGatePassed'])
        self.assertFalse(result['productionReady'])
        self.assertFalse(HEAP.paired_acceptance(rows[:2])['performanceGatePassed'])

    def test_unpaired_duplicate_or_invalid_round_is_rejected(self):
        for rows in ([self.row('baseline', 1)], [self.row('baseline', 1), self.row('baseline', 1)],
                     [self.row('baseline', 4), self.row('candidate', 4)]):
            with self.assertRaises(ValueError):
                HEAP.paired_acceptance(rows)


if __name__ == '__main__':
    unittest.main()
