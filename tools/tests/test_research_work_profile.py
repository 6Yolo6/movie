import copy
import importlib.util
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch


MAINTENANCE = Path(__file__).resolve().parents[1] / 'maintenance'
sys.path.insert(0, str(MAINTENANCE))
SPEC = importlib.util.spec_from_file_location('research_work_profile', MAINTENANCE / 'research_work_profile.py')
PROFILE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PROFILE)


def arm(iteration, mode):
    return {'round': iteration, 'mode': mode, 'rows': 18324, 'samples': 50, 'complete': True,
            'java': '17.0.20', 'warmupRounds': 5,
            'requests': [{'case': name, 'body': {'plan': {'intent': 'search'}}, 'context': {}} for name in PROFILE.CASE_NAMES],
            'cases': [{'case': name, 'samples': 50, 'successful': 50, 'failures': 0, 'p95Ms': 100, 'responsesChecked': 50,
                       'processCpuMsPerRequest': 100, 'threadAllocatedBytesPerRequest': 7000 if mode == 'candidate' else 10000,
                       'responseDigest': 'same'} for name in PROFILE.CASE_NAMES]}


class ComparisonTests(unittest.TestCase):
    def setUp(self):
        self.rows = [arm(iteration, mode) for iteration in range(1, 4) for mode in ('baseline', 'candidate')]

    def test_three_pairs_screen_without_authorizing_production(self):
        result = PROFILE.compare(self.rows)
        self.assertTrue(result['screenPassed'])
        self.assertTrue(result['correctnessPassed'])
        self.assertFalse(result['productionReady'])

    def test_single_pair_is_not_a_complete_screen(self):
        self.assertFalse(PROFILE.compare(self.rows[:2])['screenPassed'])

    def test_regressions_cannot_hide_behind_other_pairs(self):
        self.rows[3]['cases'][0]['processCpuMsPerRequest'] = 106
        result = PROFILE.compare(self.rows)
        self.assertFalse(result['screenPassed'])
        self.assertTrue(result['correctnessPassed'])

    def test_digest_difference_fails_even_when_faster(self):
        self.rows[1]['cases'][0].update(responseDigest='different', p95Ms=1, processCpuMsPerRequest=1)
        result = PROFILE.compare(self.rows)
        self.assertFalse(result['correctnessPassed'])
        self.assertFalse(result['screenPassed'])

    def test_failed_work_and_invalid_metrics_are_rejected(self):
        for field, value in [('failures', 1), ('successful', 49), ('p95Ms', float('nan')),
                             ('processCpuMsPerRequest', 0), ('threadAllocatedBytesPerRequest', -1), ('responsesChecked', 49)]:
            rows = copy.deepcopy(self.rows)
            rows[1]['cases'][0][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                PROFILE.compare(rows)

    def test_duplicate_arm_and_changed_inputs_are_rejected(self):
        with self.assertRaises(ValueError):
            PROFILE.compare(self.rows + [self.rows[0]])
        self.rows[1]['requests'][0]['context']['candidateIds'] = ['different']
        with self.assertRaises(ValueError):
            PROFILE.compare(self.rows)

    def test_workload_matrix_and_completion_are_required(self):
        self.rows[1]['cases'][0]['case'] = 'other'
        with self.assertRaises(ValueError):
            PROFILE.compare(self.rows)

    def test_targeted_gate_cannot_be_reported_as_the_full_matrix(self):
        for row in self.rows:
            row['cases'] = row['cases'][:1]
            row['requests'] = row['requests'][:1]
        result = PROFILE.compare(self.rows)
        self.assertTrue(result['targetedGatePassed'])
        self.assertFalse(result['matrixComplete'])
        self.assertFalse(result['screenPassed'])

    def test_allocation_and_sample_gates_are_independent(self):
        self.rows[1]['cases'][0]['threadAllocatedBytesPerRequest'] = 8100
        self.assertFalse(PROFILE.compare(self.rows)['screenPassed'])
        for row in self.rows:
            row['samples'] = 10
            for case in row['cases']:
                case.update(samples=10, successful=10, responsesChecked=10)
        self.assertFalse(PROFILE.compare(self.rows)['sufficientScreenSamples'])

    def test_runtime_and_warmup_inputs_must_match(self):
        for field, value in [('java', '21'), ('warmupRounds', 30)]:
            rows = copy.deepcopy(self.rows)
            rows[1][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                PROFILE.compare(rows)

    def test_case_selection_must_remain_fixed_across_pairs(self):
        for row in self.rows[:2]:
            row['cases'] = row['cases'][:1]
            row['requests'] = row['requests'][:1]
        with self.assertRaises(ValueError):
            PROFILE.compare(self.rows)


class CatalogShapeTests(unittest.TestCase):
    def test_raw_jdbc_arrays_are_required(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'catalog.json'
            path.write_text(json.dumps([{'id': 'a', 'genres': '["科幻"]', 'actors': None}]), encoding='utf-8')
            self.assertEqual(PROFILE.validate_catalog(path), 1)
            path.write_text(json.dumps([{'id': 'a', 'genres': ['科幻']}]), encoding='utf-8')
            with self.assertRaises(ValueError):
                PROFILE.validate_catalog(path)

    def test_empty_or_unmarked_rows_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'catalog.json'
            for rows in ([], {}, ['row'], [{'genres': '[]'}]):
                path.write_text(json.dumps(rows), encoding='utf-8')
                with self.subTest(rows=rows), self.assertRaises(ValueError):
                    PROFILE.validate_catalog(path)
        self.rows = [arm(1, mode) for mode in ('baseline', 'candidate')]
        self.rows[1]['complete'] = False
        with self.assertRaises(ValueError):
            PROFILE.compare(self.rows)


class IsolationTests(unittest.TestCase):
    def facts(self):
        return {'Id': 'a' * 64, 'Config': {'Labels': {'com.gying.fixture': PROFILE.KIND, 'com.gying.fixture.run': 'sample'}},
                'HostConfig': {'NetworkMode': 'none', 'Privileged': False, 'PortBindings': {},
                               'Memory': 1024 ** 3, 'NanoCpus': 4 * 10 ** 9}, 'Mounts': [{'Type': 'bind'}]}

    def test_owner_and_resource_budget_are_checked_before_mutation(self):
        facts = self.facts()
        with patch.object(PROFILE, 'inspect', return_value=facts):
            self.assertEqual(PROFILE.owned('a' * 64, 'sample'), facts)
            with self.assertRaises(RuntimeError):
                PROFILE.owned('a' * 64, 'other')
            facts['HostConfig']['Memory'] += 1
            with self.assertRaises(RuntimeError):
                PROFILE.owned('a' * 64, 'sample')

    def test_network_ports_privilege_and_volumes_are_refused(self):
        for field, value in [('NetworkMode', 'bridge'), ('Privileged', True), ('PortBindings', {'8080/tcp': [{}]})]:
            facts = self.facts()
            facts['HostConfig'][field] = value
            with self.subTest(field=field), patch.object(PROFILE, 'inspect', return_value=facts), self.assertRaises(RuntimeError):
                PROFILE.owned('a' * 64, 'sample')
        facts = self.facts()
        facts['Mounts'][0]['Type'] = 'volume'
        with patch.object(PROFILE, 'inspect', return_value=facts), self.assertRaises(RuntimeError):
            PROFILE.owned('a' * 64, 'sample')

    def test_only_scoped_application_classes_can_be_overridden(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            classes = root / 'com/gying/movie/service/impl'
            classes.mkdir(parents=True)
            (classes / 'CatalogResearchService.class').write_bytes(b'\xca\xfe\xba\xbe\x00\x00\x00=')
            self.assertEqual(len(PROFILE.candidate_manifest(root)), 1)
            (classes / 'CatalogSnapshotService.class').write_bytes(b'unapproved')
            with self.assertRaises(ValueError):
                PROFILE.candidate_manifest(root)


if __name__ == '__main__':
    unittest.main()
