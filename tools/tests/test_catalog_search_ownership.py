"""Ownership gates cannot hide eager loading or incomparable runtime measurements."""
import importlib.util
from pathlib import Path
import unittest


SPEC = importlib.util.spec_from_file_location('catalog_search_ownership',
        Path(__file__).resolve().parents[1] / 'maintenance/catalog_search_ownership.py')
OWNERSHIP = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(OWNERSHIP)


def sample(mode):
    return {'mode': 'search-' + mode, 'rows': 18324, 'processors': 2, 'maxHeapBytes': 512 * 1024 ** 2,
            'sourceQueries': 1, 'aiOwnsSnapshot': False, 'researchOwnsSnapshot': False,
            'aiViewMaterialized': False, 'researchViewMaterialized': False, 'documentsMaterialized': False,
            'digest': 'a' * 64, 'java': '17.0.20', 'retainedCatalogBytes': 15000000,
            'initializeAllocatedBytes': 180000000, 'sharedLoaded': False}


class SearchOwnershipTest(unittest.TestCase):
    def test_matching_lazy_projection_passes(self):
        result = OWNERSHIP.compare_pair(1, sample('legacy'), sample('shared'))
        self.assertTrue(result['digestEqual'])
        self.assertTrue(result['consumerViewsLazy'])
        self.assertEqual(1, result['retainedRatio'])

    def test_eager_loading_and_large_ownership_remain_visible(self):
        eager = sample('shared')
        eager.update(sharedLoaded=True, retainedCatalogBytes=120000000, initializeAllocatedBytes=440000000)
        result = OWNERSHIP.compare_pair(1, sample('legacy'), eager)
        self.assertFalse(result['consumerViewsLazy'])
        self.assertEqual(8, result['retainedRatio'])

    def test_changed_results_cannot_be_accepted_as_the_same_work(self):
        changed = sample('shared')
        changed['digest'] = 'b' * 64
        self.assertFalse(OWNERSHIP.compare_pair(1, sample('legacy'), changed)['digestEqual'])

    def test_missing_or_incomparable_measurements_fail(self):
        for key, value in [('rows', 1), ('processors', 4), ('java', '21'), ('sourceQueries', 2),
                           ('documentsMaterialized', True), ('aiOwnsSnapshot', True),
                           ('retainedCatalogBytes', -1), ('initializeAllocatedBytes', float('nan'))]:
            with self.subTest(key=key):
                result = sample('shared')
                result[key] = value
                with self.assertRaises(ValueError):
                    OWNERSHIP.compare_pair(1, sample('legacy'), result)

    def test_single_ai_consumer_requires_only_the_ai_view(self):
        old, new = sample('legacy'), sample('shared')
        old.update(mode='ai-legacy', aiOwnsSnapshot=True)
        new.update(mode='ai-shared', sharedLoaded=True, aiViewMaterialized=True)
        self.assertTrue(OWNERSHIP.compare_pair(1, old, new, 'ai')['digestEqual'])
        new['documentsMaterialized'] = True
        with self.assertRaises(ValueError):
            OWNERSHIP.compare_pair(1, old, new, 'ai')

    def test_single_research_consumer_requires_its_documents_but_no_ai_view(self):
        old, new = sample('legacy'), sample('shared')
        old.update(mode='research-legacy', researchOwnsSnapshot=True)
        new.update(mode='research-shared', sharedLoaded=True, researchViewMaterialized=True, documentsMaterialized=True)
        self.assertTrue(OWNERSHIP.compare_pair(1, old, new, 'research')['digestEqual'])
        new['aiViewMaterialized'] = True
        with self.assertRaises(ValueError):
            OWNERSHIP.compare_pair(1, old, new, 'research')


if __name__ == '__main__':
    unittest.main()
