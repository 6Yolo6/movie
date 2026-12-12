import importlib.util
from pathlib import Path
import tempfile
import unittest


SPEC = importlib.util.spec_from_file_location('catalog_loaded_profile',
        Path(__file__).resolve().parents[1] / 'maintenance/catalog_loaded_profile.py')
PROFILE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PROFILE)


class CatalogLoadedProfileTest(unittest.TestCase):
    def test_package_directory_is_not_a_classpath_root(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            package = root / PROFILE.PACKAGE
            package.mkdir(parents=True)
            (package / 'CatalogTextIndex.class').write_bytes(b'\xca\xfe\xba\xbe\x00\x00\x00\x3d')
            self.assertEqual(1, len(PROFILE.class_manifest(root, 'CatalogTextIndex')))
            with self.assertRaises(ValueError):
                PROFILE.class_manifest(package.parent, 'CatalogTextIndex')

    def test_only_the_selected_class_family_is_frozen(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            package = root / PROFILE.PACKAGE
            package.mkdir(parents=True)
            for name in ('CatalogTextIndex.class', 'CatalogTextIndex$Hit.class', 'CatalogResearchService.class'):
                (package / name).write_bytes(b'\xca\xfe\xba\xbe\x00\x00\x00\x3d')
            manifest = PROFILE.class_manifest(root, 'CatalogTextIndex')
            self.assertEqual(2, len(manifest))
            self.assertTrue(all('CatalogTextIndex' in name for name in manifest))

    def test_wrong_java_version_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            package = root / PROFILE.PACKAGE
            package.mkdir(parents=True)
            (package / 'CatalogTextIndex.class').write_bytes(b'\xca\xfe\xba\xbe\x00\x00\x00\x41')
            with self.assertRaises(ValueError):
                PROFILE.class_manifest(root, 'CatalogTextIndex')

    def test_origin_and_hash_must_both_match(self):
        loaded = {'name': 'com.gying.movie.service.impl.CatalogTextIndex', 'origin': 'file:/candidate/', 'sha256': 'a' * 64}
        PROFILE.check_loaded({'loadedClass': loaded}, 'CatalogTextIndex', 'a' * 64, True)
        for origin, digest in [('file:' + PROFILE.ORIGIN, 'a' * 64), ('file:/candidate/', 'b' * 64)]:
            with self.subTest(origin=origin, digest=digest), self.assertRaises(ValueError):
                PROFILE.check_loaded({'loadedClass': dict(loaded, origin=origin, sha256=digest)}, 'CatalogTextIndex', 'a' * 64, True)

    def test_unknown_family_or_missing_metadata_is_rejected(self):
        with self.assertRaises(ValueError):
            PROFILE.class_manifest(Path('.'), 'AnotherClass')
        with self.assertRaises(ValueError):
            PROFILE.check_loaded({}, 'CatalogTextIndex', 'a' * 64, False)

    def test_unicode_reference_requires_full_coverage_and_digest(self):
        result = {'digest': 'a' * 64, 'referenceEqual': True, 'codePointsCovered': 1114112, 'cases': 4194}
        PROFILE.check_result(result, 'unicode')
        for field, value in [('digest', None), ('referenceEqual', False), ('codePointsCovered', 128), ('cases', 3)]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                PROFILE.check_result(dict(result, **{field: value}), 'unicode')

    def test_profile_rejects_missing_nonfinite_or_incomparable_metrics(self):
        result = {'digest': 'a' * 64, 'mode': 'research-legacy', 'rows': 18324, 'processors': 2,
                  'maxHeapBytes': 512 * 1024 ** 2, 'retainedCatalogBytes': 170000000,
                  'initializeAllocatedBytes': 3200000000, 'initializeMillis': 14000}
        PROFILE.check_result(result, 'research-legacy')
        for field, value in [('rows', 10), ('processors', 4), ('mode', 'legacy'),
                             ('retainedCatalogBytes', -1), ('initializeMillis', float('nan'))]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                PROFILE.check_result(dict(result, **{field: value}), 'research-legacy')

    def test_research_contract_requires_both_branches_and_old_generation_release(self):
        result = {'digest': 'a' * 64, 'mode': 'standalone', 'contractPassed': True,
                  'syntheticRows': 10, 'queryCases': 13, 'oldDatasetReleased': True}
        PROFILE.check_result(result, 'contract')
        with self.assertRaises(ValueError):
            PROFILE.check_result(result, 'contract-shared')
        PROFILE.check_result(dict(result, mode='shared'), 'contract-shared')
        for field, value in [('contractPassed', False), ('syntheticRows', 1), ('queryCases', 2), ('oldDatasetReleased', False)]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                PROFILE.check_result(dict(result, **{field: value}), 'contract')


if __name__ == '__main__':
    unittest.main()
