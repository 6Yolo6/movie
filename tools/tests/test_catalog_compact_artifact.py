import copy
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'maintenance'))
import catalog_compact_artifact as ARTIFACT


DATA = b'\xca\xfe\xba\xbe\x00\x00\x00\x3d' + b'LocalVariableTable MethodParameters LineNumberTable'


class CompactArtifactTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.source = self.root / 'source.jar'
        self.candidate = self.root / 'candidate.jar'
        self.classes = self.root / 'classes'
        target = self.classes / ARTIFACT.MAIN
        target.parent.mkdir(parents=True)
        target.write_bytes(DATA + b'new')
        (self.classes / (ARTIFACT.PREFIX + '$ResearchEntry.class')).write_bytes(DATA + b'entry')
        self.manifest = {path.relative_to(self.classes).as_posix(): ARTIFACT.sha256(path) for path in self.classes.rglob('*.class')}
        self.jar(self.source, {ARTIFACT.MAIN: DATA + b'old'})
        self.screen = self.root / 'screen'
        self.gate = self.root / 'gate.json'
        self.gate.write_text(json.dumps({'baselineRuntimeJarSha256': ARTIFACT.sha256(self.source),
            'candidateOuterClassSha256': self.manifest[ARTIFACT.MAIN], 'inputSha256': 'd' * 64,
            'perPair': {'responseDigestEqual': True, 'retainedCatalogRatioMax': .9,
                       'initializeAllocatedRatioMax': 1.05, 'initializeProcessCpuRatioMax': 1.05},
            'pairs': 3, 'cpuCount': 2, 'heapBytes': 536870912, 'containerBytes': 1073741824}))
        for directory, mode, count in [(self.screen, 'research-legacy', 6),
                (self.root / 'catalog-research-compact-contract-v2-20261212', 'contract', 2),
                (self.root / 'catalog-research-compact-contract-shared-v2-20261212', 'contract-shared', 2),
                (self.root / 'catalog-research-compact-full-current-20261212', 'legacy', 2)]:
            self.evidence(directory, mode, count)

    def jar(self, path, entries):
        with zipfile.ZipFile(path, 'w') as archive:
            archive.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\n')
            archive.writestr('application-prod.yml', b'unchanged')
            for name, content in entries.items():
                archive.writestr(name, content)

    def evidence(self, directory, mode, count):
        directory.mkdir()
        protocol = {'family': ARTIFACT.FAMILY, 'mode': mode, 'candidateClasses': self.manifest,
                    'baselineClassSha256': 'a' * 64, 'runtimeJarSha256': ARTIFACT.sha256(self.source),
                    'inputSha256': 'd' * 64, 'cpuCount': 2, 'heapBytes': 536870912, 'containerBytes': 1073741824}
        runs = []
        for pair in range(1, count // 2 + 1):
            for arm in ('baseline', 'candidate'):
                result = {'digest': 'e' * 64, 'mode': mode, 'rows': 18324, 'processors': 2,
                          'maxHeapBytes': 536870912, 'sourceQueries': 1, 'retainedCatalogBytes': 1000 if arm == 'baseline' else 800,
                          'initializeAllocatedBytes': 2000, 'initializeProcessCpuMillis': 1000, 'initializeMillis': 1000,
                          'loadedClass': {'name': 'com.gying.movie.service.impl.CatalogResearchService',
                            'origin': 'file:/candidate/' if arm == 'candidate' else 'file:/app/movie-backend-0.0.1-SNAPSHOT.jar',
                            'sha256': self.manifest[ARTIFACT.MAIN] if arm == 'candidate' else 'a' * 64}}
                if mode.startswith('contract'):
                    result.update(mode='shared' if mode == 'contract-shared' else 'standalone', contractPassed=True,
                                  syntheticRows=10, queryCases=15, oldDatasetReleased=True)
                output = directory / f'{pair}-{arm}'
                output.mkdir()
                (output / 'result.json').write_text(json.dumps(result))
                runs.append(dict(result, pair=pair, arm=arm))
        (directory / 'protocol.json').write_text(json.dumps(protocol))
        (directory / 'summary.json').write_text(json.dumps({'complete': True, 'digestEqual': True,
                                                           'productionChanged': False, 'runs': runs}))

    def test_packaged_candidate_adds_only_the_scoped_helper_and_preserves_runtime(self):
        before = self.source.read_bytes()
        result = ARTIFACT.patch(self.source, self.classes, self.screen, self.gate, self.candidate)
        self.assertEqual(result['candidateClasses'], self.manifest)
        self.assertEqual(result['changedEntries'], sorted(self.manifest))
        self.assertFalse(result['productionReady'])
        self.assertEqual(self.source.read_bytes(), before)
        with self.assertRaises(ValueError):
            ARTIFACT.patch(self.source, self.classes, self.screen, self.gate, self.candidate)

    def test_changed_unrelated_class_or_removed_config_is_rejected(self):
        self.jar(self.candidate, {ARTIFACT.MAIN: DATA + b'new', 'com/gying/movie/service/impl/MovieQueryPlan.class': DATA})
        with self.assertRaises(ValueError):
            ARTIFACT.verify_overlay(self.source, self.candidate)
        with zipfile.ZipFile(self.candidate, 'w') as archive:
            archive.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\n')
            archive.writestr(ARTIFACT.MAIN, DATA + b'new')
        with self.assertRaises(ValueError):
            ARTIFACT.verify_overlay(self.source, self.candidate)

    def test_one_failed_pair_cannot_be_offset_by_other_pairs(self):
        summary = self.screen / 'summary.json'
        original = json.loads(summary.read_text())
        for field, value in [('initializeProcessCpuMillis', 1100), ('retainedCatalogBytes', 950), ('initializeAllocatedBytes', 2200)]:
            result = copy.deepcopy(original)
            result['runs'][1][field] = value
            summary.write_text(json.dumps(result))
            raw = {key: value for key, value in result['runs'][1].items() if key not in ('pair', 'arm')}
            (self.screen / '1-candidate/result.json').write_text(json.dumps(raw))
            with self.subTest(field=field), self.assertRaises(ValueError):
                ARTIFACT.load_screen(self.screen, self.gate)

    def test_incomplete_raw_or_contract_and_weaker_limits_are_rejected(self):
        shared = self.root / 'catalog-research-compact-contract-shared-v2-20261212/1-candidate/result.json'
        content = shared.read_bytes()
        shared.write_text('{}')
        with self.assertRaises(ValueError):
            ARTIFACT.load_screen(self.screen, self.gate)
        shared.write_bytes(content)
        gate = json.loads(self.gate.read_text())
        gate['perPair']['retainedCatalogRatioMax'] = 1.1
        self.gate.write_text(json.dumps(gate))
        with self.assertRaises(ValueError):
            ARTIFACT.load_screen(self.screen, self.gate)

    def test_wrong_loaded_class_or_candidate_bytes_cannot_pass(self):
        (self.classes / ARTIFACT.MAIN).write_bytes(DATA + b'changed')
        with self.assertRaises(ValueError):
            ARTIFACT.patch(self.source, self.classes, self.screen, self.gate, self.candidate)
        self.assertFalse(self.candidate.exists())


if __name__ == '__main__':
    unittest.main()
