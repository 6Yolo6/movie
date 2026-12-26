"""Shared profile workload validation rejects incomplete or incomparable measurements."""

import importlib.util
from pathlib import Path
import unittest


SPEC = importlib.util.spec_from_file_location(
    'work_profile_matrix', Path(__file__).resolve().parents[1] / 'maintenance/work_profile_matrix.py')
MATRIX = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MATRIX)


def rows():
    output = []
    for round_number in range(1, 4):
        for mode in ('baseline', 'candidate'):
            output.append({
                'round': round_number,
                'mode': mode,
                'complete': True,
                'samples': 50,
                'requests': [{'case': 'one'}, {'case': 'two'}],
                'rows': 50,
                'java': '17',
                'warmupRounds': 5,
                'cases': [
                    {'case': name, 'failures': 0, 'successful': 50, 'samples': 50,
                     'responsesChecked': 50, 'responseDigest': 'fixture', 'p95Ms': 10,
                     'processCpuMsPerRequest': 10, 'threadAllocatedBytesPerRequest': 10}
                    for name in ('one', 'two')],
            })
    return output


class WorkProfileMatrixTests(unittest.TestCase):
    def test_complete_paired_matrix_is_accepted(self):
        self.assertEqual(('one', 'two'), MATRIX.validate_matrix(rows(), ('one', 'two'), repeats=3, samples=50))

    def test_missing_duplicate_or_reordered_cases_are_rejected(self):
        for mutate in (
            lambda value: value.pop(),
            lambda value: value.__setitem__(1, value[0]),
            lambda value: value[0]['cases'].reverse(),
        ):
            value = rows()
            mutate(value)
            with self.assertRaises(ValueError):
                MATRIX.validate_matrix(value, ('one', 'two'), repeats=3, samples=50)

    def test_candidate_cannot_change_workload_runtime_or_sample_count(self):
        for key, replacement in (('requests', [{'case': 'other'}]), ('java', '21'), ('samples', 49)):
            value = rows()
            value[1][key] = replacement
            with self.subTest(key=key), self.assertRaises(ValueError):
                MATRIX.validate_matrix(value, ('one', 'two'), repeats=3, samples=50)

    def test_missing_response_digest_and_failed_samples_are_rejected(self):
        for key, replacement in (('responseDigest', ''), ('failures', 1), ('responsesChecked', 49),
                                 ('processCpuMsPerRequest', float('nan'))):
            value = rows()
            value[1]['cases'][0][key] = replacement
            with self.subTest(key=key), self.assertRaises(ValueError):
                MATRIX.validate_matrix(value, ('one', 'two'), repeats=3, samples=50)

    def test_screening_subset_is_explicit_and_keeps_declared_order(self):
        value = rows()
        for row in value:
            row['requests'] = row['requests'][:1]
            row['cases'] = row['cases'][:1]
        self.assertEqual(('one',), MATRIX.validate_matrix(value, ('one', 'two'), repeats=3,
                                                           samples=50, allow_subset=True))
        with self.assertRaises(ValueError):
            MATRIX.validate_matrix(value, ('one', 'two'), repeats=3, samples=50)


if __name__ == '__main__':
    unittest.main()
