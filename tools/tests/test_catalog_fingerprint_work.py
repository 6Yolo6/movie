import copy
import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest


TOOLS = Path(__file__).resolve().parents[1] / 'maintenance'
sys.path.insert(0, str(TOOLS))
SPEC = importlib.util.spec_from_file_location('catalog_fingerprint_work', TOOLS / 'catalog_fingerprint_work.py')
WORK = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(WORK)


class CatalogFingerprintWorkTest(unittest.TestCase):
    def result(self):
        return dict(mode='fingerprint-work-counts', rows=18324, repeats=32, pageSize=200, processors=2,
                    maxHeapBytes=512 * 1024 ** 2, countOnly=True, providerRemoved=True, sourceQueries=1,
                    gcNames=['G1 Young Generation', 'G1 Old Generation'],
                    productionReady=False,
                    loadedClass=dict(name='com.gying.movie.service.impl.CatalogResearchService',
                        origin='file:/candidate/', sha256='a' * 64),
                    frozenJdbcClass=dict(name='com.gying.movie.service.impl.CatalogSnapshotProfile$FrozenJdbc',
                        origin='file:/frozen-probe/', sha256='b' * 64),
                    cases=[dict(case=name, calls=calls, sha256Calls=0, digest='c' * 64)
                           for name, calls in WORK.CASES.items()],
                    firstPage=dict(total=18324, documents=[dict(id=str(index)) for index in range(200)]))

    def check(self, result):
        WORK.check_result(result, 'a' * 64, 'file:/candidate/', 'b' * 64)

    def test_complete_count_only_result_passes_without_latency_claim(self):
        self.check(self.result())

    def test_original_bare_name_helpers_are_verified_without_unrelated_wrapper(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            package = root / WORK.PACKAGE
            package.mkdir(parents=True)
            expected = {}
            for name in ('CatalogSnapshotProfile.class', 'CatalogSnapshotProfile$FrozenJdbc.class'):
                path = package / name
                path.write_bytes(name.encode())
                expected[name] = WORK.sha(path)
            (package / 'CatalogLoadedProfile.class').write_bytes(b'unused wrapper')
            self.assertEqual(expected, WORK.helper_manifest(root, expected))

    def test_helper_missing_changed_extra_or_package_prefixed_names_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            package = root / WORK.PACKAGE
            package.mkdir(parents=True)
            expected = {}
            for name in ('CatalogSnapshotProfile.class', 'CatalogSnapshotProfile$FrozenJdbc.class'):
                path = package / name
                path.write_bytes(name.encode())
                expected[name] = WORK.sha(path)
            with self.assertRaises(ValueError):
                WORK.helper_manifest(root, {str(WORK.PACKAGE / name): digest for name, digest in expected.items()})
            with self.assertRaises(ValueError):
                WORK.helper_manifest(root, dict(expected, missing='a' * 64))
            (package / 'CatalogSnapshotProfile.class').write_bytes(b'changed')
            with self.assertRaises(ValueError):
                WORK.helper_manifest(root, expected)
            (package / 'CatalogSnapshotProfile.class').write_bytes(b'CatalogSnapshotProfile.class')
            (package / 'CatalogSnapshotProfile$Extra.class').write_bytes(b'extra')
            with self.assertRaises(ValueError):
                WORK.helper_manifest(root, expected)

    def test_protocol_or_provider_state_change_is_rejected(self):
        changes = dict(rows=100, repeats=1, pageSize=20, processors=4, maxHeapBytes=1024 ** 3,
                       countOnly=False, providerRemoved=False, sourceQueries=2, productionReady=True)
        for name, value in changes.items():
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.check(dict(self.result(), **{name: value}))

    def test_missing_changed_or_duplicated_gc_names_are_rejected(self):
        for names in (None, [], ['Copy', 'MarkSweepCompact'], ['G1 Old Generation'] * 2):
            with self.subTest(names=names), self.assertRaises(ValueError):
                self.check(dict(self.result(), gcNames=names))

    def test_actual_class_and_entire_helper_provenance_are_required(self):
        for field in ('loadedClass', 'frozenJdbcClass'):
            for key, value in [('origin', 'file:/wrong/'), ('sha256', 'd' * 64)]:
                result = self.result()
                result[field][key] = value
                with self.subTest(field=field, key=key), self.assertRaises(ValueError):
                    self.check(result)

    def test_missing_duplicate_or_incomplete_cases_are_rejected(self):
        for cases in [self.result()['cases'][:-1], [self.result()['cases'][0]] * 4]:
            with self.subTest(cases=cases), self.assertRaises(ValueError):
                self.check(dict(self.result(), cases=cases))
        result = self.result()
        result['cases'][1]['calls'] = 1
        with self.assertRaises(ValueError):
            self.check(result)

    def test_noninteger_negative_or_missing_work_counts_are_rejected(self):
        for value in (True, -1, 0.1, float('inf'), None):
            result = self.result()
            result['cases'][0]['sha256Calls'] = value
            with self.subTest(value=value), self.assertRaises(ValueError):
                self.check(result)
        for field in ('sourceQueries',):
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.check(dict(self.result(), **{field: True}))

    def test_boolean_call_count_or_invalid_digest_is_rejected(self):
        for key, value in [('calls', True), ('digest', 'bad')]:
            result = self.result()
            result['cases'][0][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.check(result)

    def test_complete_first_page_is_required(self):
        for page in (None, dict(total=10, documents=[{}] * 200), dict(total=18324, documents=[]),
                     dict(total=18324, documents={str(index): {} for index in range(200)})):
            with self.subTest(page=page), self.assertRaises(ValueError):
                self.check(dict(self.result(), firstPage=page))

    def memo(self, candidate=True):
        result = self.result()
        result.update(mode='fingerprint-memo-contract', sourceQueries=3, unchangedSnapshotReused=True,
                      changedSnapshotReplaced=True, fingerprintChanged=True, oldDatasetReleased=True,
                      staleDenseRejected=1, baselineHeapBytes=1000, indexedHeapBytes=2000, retainedCatalogBytes=1000,
                      firstPageDigest='c' * 64, fullDocumentDigest='d' * 64, changedPageDigest='e' * 64,
                      coldFirstPageHashes=200 if candidate else 18324, warmDocumentHashes=0,
                      fullExportHashes=18124 if candidate else 0, unchangedRefreshHashes=0 if candidate else 18324,
                      changedRefreshHashes=200 if candidate else 18324,
                      cacheSizeAfterFullExport=18324 if candidate else -1,
                      cacheSizeAfterUnchangedRefresh=18324 if candidate else -1,
                      cacheSizeAfterChangedRefresh=200 if candidate else -1,
                      concurrent=dict(calls=8, responsesEqual=True, sha256Calls=200 if candidate else 0,
                                      cacheSize=200 if candidate else -1))
        return result

    def check_memo(self, result, candidate=True):
        WORK.check_memo_result(result, 'a' * 64, 'file:/candidate/', 'b' * 64, candidate)

    def test_complete_memo_and_original_snapshot_contracts_pass(self):
        self.check_memo(self.memo())
        self.check_memo(self.memo(False), False)

    def test_memo_refresh_change_stale_and_release_contracts_are_required(self):
        for name in ('unchangedSnapshotReused', 'changedSnapshotReplaced', 'fingerprintChanged', 'oldDatasetReleased'):
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.check_memo(dict(self.memo(), **{name: False}))
        with self.assertRaises(ValueError):
            self.check_memo(dict(self.memo(), staleDenseRejected=True))

    def test_memo_full_population_and_positive_heap_are_required(self):
        for name, value in [('baselineHeapBytes', 0), ('indexedHeapBytes', 1), ('retainedCatalogBytes', float('inf')),
                            ('cacheSizeAfterFullExport', 200), ('cacheSizeAfterUnchangedRefresh', 0),
                            ('cacheSizeAfterChangedRefresh', 18324)]:
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.check_memo(dict(self.memo(), **{name: value}))

    def test_memo_repeated_or_noninteger_hash_work_is_rejected(self):
        for name, value in [('warmDocumentHashes', 6400), ('fullExportHashes', 18324),
                            ('unchangedRefreshHashes', 18324), ('coldFirstPageHashes', True)]:
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.check_memo(dict(self.memo(), **{name: value}))

    def test_memo_concurrent_duplicate_hashes_or_response_changes_are_rejected(self):
        for name, value in [('calls', 1), ('responsesEqual', False), ('sha256Calls', 1600), ('cacheSize', 1600)]:
            result = self.memo()
            result['concurrent'][name] = value
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.check_memo(result)

    def ownership(self):
        identifier, run_id, image = '1' * 64, '2' * 12, 'sha256:' + '3' * 64
        mounts = {'/probe': (Path('C:/fixture/probe'), False), '/results': (Path('C:/fixture/results'), True)}
        facts = dict(id=identifier, image=image, labels={'com.gying.fixture': WORK.KIND, 'com.gying.fixture.run': run_id},
                     user='10001:10001', memory=1024 ** 3, swap=1024 ** 3, cpu=2 * 10 ** 9,
                     network='none', ports={}, privileged=False, readonly=True,
                     mounts=[dict(Destination=target, Source=str(path), Type='bind', RW=writable)
                             for target, (path, writable) in mounts.items()])
        return facts, identifier, run_id, image, mounts

    def test_exact_disposable_fixture_ownership_passes(self):
        facts, identifier, run_id, image, mounts = self.ownership()
        self.assertIs(facts, WORK.validate_owned(facts, identifier, run_id, image, mounts))

    def test_mutated_identity_isolation_or_writable_scope_is_rejected(self):
        facts, identifier, run_id, image, mounts = self.ownership()
        changes = dict(id='4' * 64, image='sha256:' + '4' * 64, user='root', memory=2 * 1024 ** 3,
                       swap=2 * 1024 ** 3, cpu=4 * 10 ** 9, network='bridge', ports={'80/tcp': []},
                       privileged=True, readonly=False, labels={})
        for key, value in changes.items():
            with self.subTest(key=key), self.assertRaises(ValueError):
                WORK.validate_owned(dict(facts, **{key: value}), identifier, run_id, image, mounts)
        for key, value in [('RW', True), ('Source', 'C:/private'), ('Type', 'volume')]:
            altered = copy.deepcopy(facts)
            altered['mounts'][0][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                WORK.validate_owned(altered, identifier, run_id, image, mounts)


if __name__ == '__main__':
    unittest.main()
