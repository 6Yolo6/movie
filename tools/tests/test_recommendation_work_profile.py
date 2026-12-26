import importlib.util
import math
from pathlib import Path
import sys
import unittest


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'maintenance'))
SPEC = importlib.util.spec_from_file_location('recommendation_work_profile', ROOT / 'maintenance/recommendation_work_profile.py')
HOST = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(HOST)


def case(name, digest='same', bytes_count=100, returned=12, p95=10.0, cpu=10.0, allocation=100.0):
    return {'case': name, 'responseDigest': digest, 'responseBytes': bytes_count, 'returned': returned,
            'firstOutput': [{'movie': {'id': str(index), 'rating': 8.0}, 'score': .3,
                             'signals': {'content': .2, 'collaborative': 0.0, 'quality': .8, 'popularity': .1},
                             'reasons': ['same']} for index in range(returned)],
            'responseDigest': digest,
            'p95Ms': p95, 'processCpuMsPerRequest': cpu, 'threadAllocatedBytesPerRequest': allocation,
            'samples': 50, 'successful': 50, 'failures': 0, 'responsesChecked': 50}


def rows():
    result = []
    for round_number in range(1, 4):
        for mode in ('baseline', 'candidate'):
            result.append({'round': round_number, 'mode': mode, 'complete': True, 'rows': 18324, 'samples': 50, 'warmupRounds': 10,
                           'java': '17.0.20', 'requests': [{'case': name} for name in HOST.CASE_NAMES],
                           'cases': [case(name) for name in HOST.CASE_NAMES]})
    return result


def equivalence(value):
    return {'complete': True, 'bitExactSameProcessPassed': True, 'rows': 18324, 'java': '17.0.20',
            'requests': value[0]['requests'], 'comparisons': [{'case': name, 'bitExact': True, 'replays': 3} for name in HOST.CASE_NAMES]}


class RecommendationWorkProfileTest(unittest.TestCase):
    def test_complete_equal_workload_passes_only_when_all_three_pairs_save_allocation(self):
        value = rows()
        result = HOST.compare(value, 3, 50, equivalence(value))
        self.assertTrue(result['correctnessPassed'])
        self.assertFalse(result['performancePassed'])
        rows_value = rows()
        for row in rows_value:
            if row['mode'] == 'candidate':
                for item in row['cases']:
                    item['p95Ms'] = 9.0
                    item['processCpuMsPerRequest'] = 9.0
                    item['threadAllocatedBytesPerRequest'] = 70.0
        result = HOST.compare(rows_value, 3, 50, equivalence(rows_value))
        self.assertTrue(result['screenPassed'])
        self.assertFalse(result['fullFixtureGatePassed'])
        self.assertFalse(result['productionReady'])

    def test_response_shape_and_p95_are_independent_gates(self):
        value = rows()
        value[1]['cases'][0]['firstOutput'][0]['reasons'] = ['changed']
        self.assertFalse(HOST.compare(value, 3, 50, equivalence(value))['correctnessPassed'])
        value = rows()
        value[1]['cases'][0]['p95Ms'] = 12.1
        self.assertFalse(HOST.compare(value, 3, 50, equivalence(value))['performancePassed'])
        value = rows()
        value[1]['cases'][0]['responseBytes'] = 101
        self.assertFalse(HOST.compare(value, 3, 50, equivalence(value))['correctnessPassed'])

    def test_shared_jvm_exact_evidence_is_mandatory_and_input_bound(self):
        value = rows()
        self.assertFalse(HOST.compare(value, 3, 50)['correctnessPassed'])
        proof = equivalence(value)
        proof['requests'] = []
        self.assertFalse(HOST.compare(value, 3, 50, proof)['correctnessPassed'])

    def test_only_score_math_fields_allow_bounded_cross_process_ulp_drift(self):
        value = rows()
        changed = value[1]['cases'][0]
        changed['firstOutput'][0]['signals']['content'] = math.nextafter(.2, 1)
        changed['responseDigest'] = 'different-floating-text'
        changed['responseBytes'] += 1
        self.assertTrue(HOST.compare(value, 3, 50, equivalence(value))['correctnessPassed'])
        self.assertFalse(HOST.compare(value, 3, 50)['correctnessPassed'])
        changed['firstOutput'][0]['movie']['rating'] = math.nextafter(8.0, 9)
        self.assertFalse(HOST.compare(value, 3, 50, equivalence(value))['correctnessPassed'])

    def test_large_score_difference_signed_zero_or_changed_result_order_fails(self):
        value = rows()
        value[1]['cases'][0]['firstOutput'][0]['score'] += 1e-12
        self.assertFalse(HOST.compare(value, 3, 50, equivalence(value))['correctnessPassed'])
        value = rows()
        value[1]['cases'][0]['firstOutput'][0]['signals']['collaborative'] = -0.0
        self.assertFalse(HOST.compare(value, 3, 50, equivalence(value))['correctnessPassed'])
        value = rows()
        value[1]['cases'][0]['firstOutput'].reverse()
        self.assertFalse(HOST.compare(value, 3, 50, equivalence(value))['correctnessPassed'])

    def test_empty_results_do_not_get_a_weaker_allocation_target(self):
        value = rows()
        for row in value:
            row['cases'][-1] = case('empty', returned=0)
        result = HOST.compare(value, 3, 50, equivalence(value))
        self.assertFalse(result['performancePassed'])
        self.assertEqual(result['pairs'][0]['cases'][-1]['allocationTarget'], .8)

    def test_extra_or_incomplete_arms_cannot_be_hidden(self):
        value = rows()
        value.append(dict(value[0], round=4))
        with self.assertRaises(ValueError):
            HOST.compare(value, 3, 50)
        value = rows()
        value[0]['complete'] = False
        with self.assertRaises(ValueError):
            HOST.compare(value, 3, 50)

    def test_missing_case_pair_or_incomplete_samples_is_rejected(self):
        value = rows()
        value[0]['cases'].pop()
        with self.assertRaises(ValueError):
            HOST.compare(value, 3, 50)
        value = rows()
        value[1]['samples'] = 49
        with self.assertRaises(ValueError):
            HOST.compare(value, 3, 50)
        value = rows()
        value[1]['cases'][0]['successful'] = 49
        with self.assertRaises(ValueError):
            HOST.compare(value, 3, 50)

    def test_all_declared_cases_are_required(self):
        value = rows()
        value[0]['cases'][0]['case'] = 'unexpected'
        with self.assertRaises(ValueError):
            HOST.compare(value, 3, 50)

    def test_invalid_measurements_cannot_pass(self):
        for field, invalid in (('p95Ms', 0), ('processCpuMsPerRequest', float('nan')), ('threadAllocatedBytesPerRequest', float('inf'))):
            value = rows()
            value[0]['cases'][0][field] = invalid
            with self.assertRaises(ValueError):
                HOST.compare(value, 3, 50)

    def test_candidate_manifest_is_strict_and_bounded(self):
        with self.assertRaises(ValueError):
            HOST.candidate_manifest(ROOT)


if __name__ == '__main__':
    unittest.main()
