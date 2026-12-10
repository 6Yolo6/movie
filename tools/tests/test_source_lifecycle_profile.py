import copy
import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'tools/maintenance'))
import source_lifecycle_profile as PROFILE

SPEC = importlib.util.spec_from_file_location('source_lifecycle_worker', ROOT / 'tools/benchmarks/source_lifecycle_worker.py')
WORKER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(WORKER)


class SourceLifecycleProfileTest(unittest.TestCase):
    def report(self):
        digest = 'a' * 64
        rows = []
        for generation in range(1, 4):
            concurrency = 2 if generation == 2 else 1
            rows.append({'generation': generation, 'concurrency': concurrency, 'readyMillis': 200,
                         'cold': [{'millis': 4000, 'digest': digest} for _ in range(concurrency)],
                         'warm': {'millis': 1000, 'digest': digest},
                         'coldUpstream': {'home': concurrency + 2, 'powGet': 1, 'powPost': 1, 'loginGet': 1, 'loginPost': 1},
                         'warmUpstream': {'home': 1, 'powGet': 0, 'powPost': 0, 'loginGet': 0, 'loginPost': 0},
                         'memoryReady': {'VmRSS': 40000000, 'VmHWM': 40000000},
                         'memoryAfterBusiness': {'VmRSS': 41000000, 'VmHWM': 41000000}})
        return {'schema': 1, 'protocolComplete': True, 'sourceSha256': 'b' * 64, 'pythonVersion': '3.12.14',
                'rows': rows, 'runtimeAccountApplied': True, 'runtimeAccountSurvivesRestart': False,
                'drain': {'aliveWhileBusinessBlocked': True, 'businessDigest': digest, 'exitCode': 0, 'releaseToExitMillis': 100},
                'productionReady': False, 'limitations': []}

    def facts(self, stage):
        return {'Id': 'c' * 64, 'Image': 'sha256:' + 'd' * 64,
                'Config': {'Labels': {PROFILE.LABEL: PROFILE.KIND, PROFILE.RUN_LABEL: 'e' * 12,
                                      PROFILE.TASK_LABEL: PROFILE.TASK}},
                'HostConfig': {'NetworkMode': 'none', 'PortBindings': {}, 'Privileged': False,
                               'ReadonlyRootfs': True, 'Memory': 256 * 1024 ** 2, 'NanoCpus': 10 ** 9,
                               'CapDrop': ['ALL'], 'PidsLimit': 128, 'SecurityOpt': ['no-new-privileges:true']},
                'Mounts': [{'RW': False, 'Type': 'bind', 'Destination': '/fixture-source', 'Source': str(stage)}]}

    def test_completed_diagnosis_never_admits_an_env_only_restart(self):
        result = PROFILE.review(self.report(), 'b' * 64)
        self.assertTrue(result['diagnosisCompleted'])
        self.assertFalse(result['runtimeAccountSurvivesRestart'])
        self.assertFalse(result['directEnvRestartAdmitted'])
        self.assertFalse(result['productionReady'])

    def test_restored_account_alone_does_not_admit_lifecycle_migration(self):
        report = self.report()
        report['runtimeAccountSurvivesRestart'] = True
        result = PROFILE.review(report, 'b' * 64)
        self.assertFalse(result['directEnvRestartAdmitted'])
        self.assertFalse(result['productionReady'])

    def test_missing_generation_or_changed_source_is_rejected(self):
        report = self.report()
        report['rows'].pop()
        with self.assertRaises(ValueError):
            PROFILE.review(report, 'b' * 64)
        with self.assertRaises(ValueError):
            PROFILE.review(self.report(), 'f' * 64)

    def test_timing_rejects_nonfinite_boolean_and_unbounded_values(self):
        for value in (float('nan'), float('inf'), True, -1, 20001):
            with self.subTest(value=value):
                report = self.report()
                report['rows'][0]['cold'][0]['millis'] = value
                with self.assertRaises(ValueError):
                    PROFILE.review(report, 'b' * 64)

    def test_unknown_response_fields_are_not_exported(self):
        for target in ('root', 'timing'):
            report = self.report()
            (report if target == 'root' else report['rows'][0]['warm'])['rawResponse'] = 'not allowed'
            with self.assertRaises(ValueError):
                PROFILE.review(report, 'b' * 64)

    def test_auth_duplicates_missing_memory_and_response_drift_are_rejected(self):
        updates = [lambda report: report['rows'][1]['coldUpstream'].update(powPost=2),
                   lambda report: report['rows'][0].pop('memoryReady'),
                   lambda report: report['rows'][2]['warm'].update(digest='f' * 64)]
        for update in updates:
            report = self.report()
            update(report)
            with self.assertRaises(ValueError):
                PROFILE.review(report, 'b' * 64)

    def test_counter_deltas_require_all_monotonic_integer_fields(self):
        before = {name: 1 for name in WORKER.COUNTERS}
        after = {name: 2 for name in WORKER.COUNTERS}
        self.assertEqual({name: 1 for name in WORKER.COUNTERS}, WORKER.counts_delta(before, after))
        for replacement in ({}, {**after, 'home': 0}, {**after, 'home': True}):
            with self.assertRaises(ValueError):
                WORKER.counts_delta(before, replacement)

    def test_empty_or_partial_business_result_is_rejected(self):
        for payload in ({'items': []}, {'ok': True}, {'items': [{'mid': 'LC01'}]}):
            with self.assertRaises(ValueError):
                WORKER.business_digest(payload, 'http://127.0.0.1:1234')

    def test_only_owned_cap_dropped_fixture_can_be_controlled(self):
        with tempfile.TemporaryDirectory() as directory:
            stage = Path(directory).resolve()
            facts = self.facts(stage)
            PROFILE.validate_owned(facts, 'c' * 64, 'e' * 12, stage, 'sha256:' + 'd' * 64)
            mutations = [lambda changed: changed['HostConfig'].update(NetworkMode='bridge'),
                         lambda changed: changed['HostConfig'].update(PortBindings={'8091/tcp': []}),
                         lambda changed: changed['HostConfig'].update(CapDrop=[]),
                         lambda changed: changed['Mounts'][0].update(RW=True),
                         lambda changed: changed['Config']['Labels'].update({PROFILE.TASK_LABEL: 'other'}),
                         lambda changed: changed.update(Image='sha256:' + 'f' * 64)]
            for mutation in mutations:
                changed = copy.deepcopy(facts)
                mutation(changed)
                with self.assertRaises(ValueError):
                    PROFILE.validate_owned(changed, 'c' * 64, 'e' * 12, stage, 'sha256:' + 'd' * 64)


if __name__ == '__main__':
    unittest.main()
