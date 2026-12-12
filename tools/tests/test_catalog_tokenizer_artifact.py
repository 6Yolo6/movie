import copy
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest
import warnings
import zipfile


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'maintenance'))
import catalog_tokenizer_artifact as ARTIFACT


DATA = b'\xca\xfe\xba\xbe\x00\x00\x00\x3d' + b'LocalVariableTable LineNumberTable MethodParameters'


class TokenizerArtifactTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.source, self.candidate = self.root / 'source.jar', self.root / 'candidate.jar'
        self.jar(self.source, {ARTIFACT.MAIN: DATA + b'old'})

    def jar(self, path, entries):
        with zipfile.ZipFile(path, 'w') as archive:
            archive.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\n')
            if 'application-prod.yml' not in entries:
                archive.writestr('application-prod.yml', b'unchanged')
            for name, content in entries.items():
                archive.writestr(name, content)

    def test_exact_outer_class_change_and_metadata_are_allowed(self):
        self.jar(self.candidate, {ARTIFACT.MAIN: DATA + b'new'})
        result = ARTIFACT.verify_overlay(self.source, self.candidate)
        self.assertEqual(result['changedEntries'], [ARTIFACT.MAIN])
        self.assertTrue(result['unrelatedEntriesPreserved'])
        self.assertFalse(result['productionReady'])

    def test_changed_config_new_classes_or_other_family_are_rejected(self):
        for entry in ('application-prod.yml', ARTIFACT.PREFIX + '$New.class',
                      'com/gying/movie/service/impl/CatalogResearchService.class'):
            with self.subTest(entry=entry):
                self.jar(self.candidate, {ARTIFACT.MAIN: DATA + b'new', entry: DATA})
                with self.assertRaises(ValueError):
                    ARTIFACT.verify_overlay(self.source, self.candidate)

    def test_no_change_invalid_java_or_lost_metadata_are_rejected(self):
        for content in (DATA + b'old', b'invalid', DATA[:6] + b'\x00\x41' + DATA[8:], DATA[:8] + b'new'):
            with self.subTest(content=content):
                self.jar(self.candidate, {ARTIFACT.MAIN: content})
                with self.assertRaises(ValueError):
                    ARTIFACT.verify_overlay(self.source, self.candidate)

    def test_duplicate_and_real_signatures_are_rejected(self):
        self.jar(self.candidate, {ARTIFACT.MAIN: DATA + b'new', 'META-INF/key.RSA': b'signed'})
        with self.assertRaises(ValueError):
            ARTIFACT.verify_overlay(self.source, self.candidate)
        self.jar(self.candidate, {ARTIFACT.MAIN: DATA + b'new'})
        with warnings.catch_warnings():
            warnings.simplefilter('ignore')
            with zipfile.ZipFile(self.candidate, 'a') as archive:
                archive.writestr(ARTIFACT.MAIN, DATA)
        with self.assertRaises(ValueError):
            ARTIFACT.verify_overlay(self.source, self.candidate)

    def test_unused_legacy_family_class_is_preserved_and_not_added_to_screen(self):
        legacy = ARTIFACT.PREFIX + '$Posting.class'
        self.jar(self.source, {ARTIFACT.MAIN: DATA + b'old', legacy: DATA + b'legacy'})
        self.jar(self.candidate, {ARTIFACT.MAIN: DATA + b'new', legacy: DATA + b'legacy'})
        screen = {ARTIFACT.MAIN: hashlib.sha256(DATA + b'new').hexdigest()}
        result = ARTIFACT.verify_overlay(self.source, self.candidate, screen_classes=screen)
        self.assertEqual(result['candidateClasses'], screen)
        self.assertEqual(result['preservedLegacyFamilyClasses'], {legacy: hashlib.sha256(DATA + b'legacy').hexdigest()})
        self.jar(self.candidate, {ARTIFACT.MAIN: DATA + b'new', legacy: DATA + b'changed'})
        with self.assertRaises(ValueError):
            ARTIFACT.verify_overlay(self.source, self.candidate, screen_classes=screen)

    def make_screen(self):
        protocol = {'family': ARTIFACT.FAMILY, 'mode': 'research-legacy',
                    'order': [['baseline', 'candidate'], ['candidate', 'baseline'], ['baseline', 'candidate']],
                    'runtimeJarSha256': ARTIFACT.sha256(self.source), 'baselineClassSha256': 'a' * 64,
                    'candidateClasses': {ARTIFACT.MAIN: hashlib.sha256(DATA + b'new').hexdigest()}}
        runs = []
        for pair in range(1, 4):
            for arm in ('baseline', 'candidate'):
                raw = {'mode': 'research-legacy', 'rows': 18324, 'processors': 2, 'maxHeapBytes': 536870912,
                       'digest': 'b' * 64, 'sourceQueries': 1, 'retainedCatalogBytes': 170000000,
                       'initializeAllocatedBytes': 1000000 if arm == 'baseline' else 700000,
                       'initializeProcessCpuMillis': 1000, 'initializeMillis': 1000,
                       'loadedClass': {'name': 'com.gying.movie.service.impl.CatalogTextIndex',
                           'origin': 'file:/candidate/' if arm == 'candidate' else 'file:/app/movie-backend-0.0.1-SNAPSHOT.jar',
                           'sha256': protocol['candidateClasses'][ARTIFACT.MAIN] if arm == 'candidate' else 'a' * 64}}
                directory = self.root / f'{pair}-{arm}'
                directory.mkdir(exist_ok=True)
                (directory / 'result.json').write_text(json.dumps(raw))
                runs.append(dict(raw, pair=pair, arm=arm))
        (self.root / 'protocol.json').write_text(json.dumps(protocol))
        report = {'complete': True, 'productionChanged': False, 'runs': runs}
        summary = self.root / 'summary.json'
        summary.write_text(json.dumps(report))
        return summary, report

    def test_screen_binds_all_raw_pairs_origins_and_per_pair_cost(self):
        summary, report = self.make_screen()
        self.assertTrue(ARTIFACT.load_screen(summary)['acceptance']['screenPassed'])
        for field, value in [('initializeProcessCpuMillis', 1100), ('initializeAllocatedBytes', 900000),
                             ('digest', 'c' * 64), ('sourceQueries', 2)]:
            changed = copy.deepcopy(report)
            changed['runs'][1][field] = value
            summary.write_text(json.dumps(changed))
            raw = {key: value for key, value in changed['runs'][1].items() if key not in ('pair', 'arm')}
            (self.root / '1-candidate/result.json').write_text(json.dumps(raw))
            with self.subTest(field=field), self.assertRaises(ValueError):
                ARTIFACT.load_screen(summary)
        summary, _ = self.make_screen()
        (self.root / '2-candidate/result.json').write_text('{}')
        with self.assertRaises(ValueError):
            ARTIFACT.load_screen(summary)

    def test_patch_is_bound_to_the_screen_and_refuses_overwrite(self):
        summary, _ = self.make_screen()
        classes = self.root / 'classes'
        target = classes / ARTIFACT.MAIN
        target.parent.mkdir(parents=True)
        target.write_bytes(DATA + b'new')
        before = self.source.read_bytes()
        report = ARTIFACT.patch(self.source, classes, summary, self.candidate)
        self.assertEqual(report['changedEntries'], [ARTIFACT.MAIN])
        self.assertEqual(before, self.source.read_bytes())
        with self.assertRaises(ValueError):
            ARTIFACT.patch(self.source, classes, summary, self.candidate)


if __name__ == '__main__':
    unittest.main()
