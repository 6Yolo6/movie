import hashlib
import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile


MAINTENANCE = Path(__file__).resolve().parents[1] / 'maintenance'
sys.path.insert(0, str(MAINTENANCE))
SPEC = importlib.util.spec_from_file_location('research_runtime_patch', MAINTENANCE / 'research_runtime_patch.py')
PATCH = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PATCH)
CLASS = 'com/gying/movie/service/impl/CatalogResearchService.class'
HOME_CLASS = 'com/gying/movie/mapper/MovieMetadataMapper.class'
DATA = b'\xca\xfe\xba\xbe\x00\x00\x00\x3d' + b'fixture'


class RuntimePatchTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.source = self.root / 'source.jar'
        self.classes = self.root / 'classes'
        self.target = self.classes / CLASS
        self.target.parent.mkdir(parents=True)
        self.target.write_bytes(DATA)
        with zipfile.ZipFile(self.source, 'w') as original:
            original.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\nMain-Class: fixture.Application\n')
            original.writestr(CLASS, b'old-class')
            original.writestr('application-prod.yml', b'unchanged-configuration')

    def test_only_reviewed_classes_change_and_source_bytes_are_preserved(self):
        before = self.source.read_bytes()
        output = self.root / 'candidate.jar'
        report = PATCH.patch(self.source, self.classes, output)
        self.assertEqual(report['changedEntries'], [CLASS])
        self.assertTrue(report['unrelatedEntriesPreserved'])
        self.assertFalse(report['productionReady'])
        self.assertEqual(self.source.read_bytes(), before)
        with zipfile.ZipFile(output) as candidate:
            self.assertEqual(candidate.read(CLASS), DATA)
            self.assertEqual(candidate.read('application-prod.yml'), b'unchanged-configuration')
        self.assertEqual(report['candidateJarSha256'], hashlib.sha256(output.read_bytes()).hexdigest())
        verified = PATCH.verify_overlay(self.source, output)
        self.assertEqual(verified['changedEntries'], [CLASS])
        self.assertEqual(verified['candidateClasses'][CLASS], hashlib.sha256(DATA).hexdigest())

    def test_new_scoped_helper_classes_are_added(self):
        helper = self.target.with_name('CatalogResearchService$RequestNormalization.class')
        helper.write_bytes(DATA)
        report = PATCH.patch(self.source, self.classes, self.root / 'candidate.jar')
        self.assertEqual(len(report['changedEntries']), 2)

    def test_unrelated_classes_are_rejected(self):
        self.target.with_name('CatalogSnapshotService.class').write_bytes(DATA)
        with self.assertRaises(ValueError):
            PATCH.patch(self.source, self.classes, self.root / 'candidate.jar')

    def test_non_java17_or_invalid_class_files_are_rejected(self):
        for content in (b'invalid', DATA[:6] + b'\x00\x41' + DATA[8:], DATA[:4] + b'\xff\xff' + DATA[6:]):
            self.target.write_bytes(content)
            with self.subTest(content=content), self.assertRaises(ValueError):
                PATCH.patch(self.source, self.classes, self.root / 'candidate.jar')

    def test_existing_outputs_and_source_overwrites_are_refused(self):
        with self.assertRaises(ValueError):
            PATCH.patch(self.source, self.classes, self.source)
        output = self.root / 'candidate.jar'
        output.write_bytes(b'keep')
        with self.assertRaises(ValueError):
            PATCH.patch(self.source, self.classes, output)
        self.assertEqual(output.read_bytes(), b'keep')

    def test_signed_jars_are_refused(self):
        with zipfile.ZipFile(self.source, 'a') as original:
            original.writestr('META-INF/RELEASE.SF', b'signature')
        with self.assertRaises(ValueError):
            PATCH.patch(self.source, self.classes, self.root / 'candidate.jar')
        with self.assertRaises(ValueError):
            PATCH.verify_overlay(self.source, self.source)

    def test_empty_spring_boot_marker_is_not_a_crypto_signature(self):
        with zipfile.ZipFile(self.source, 'a') as original:
            original.writestr('META-INF/BOOT.SF', b'')
        output = self.root / 'candidate.jar'
        report = PATCH.patch(self.source, self.classes, output)
        self.assertTrue(report['unrelatedEntriesPreserved'])
        with zipfile.ZipFile(output) as candidate:
            self.assertEqual(candidate.read('META-INF/BOOT.SF'), b'')

    def test_existing_debugging_metadata_cannot_be_dropped(self):
        source = self.root / 'debug-source.jar'
        with zipfile.ZipFile(source, 'w') as original:
            original.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\n')
            original.writestr(CLASS, DATA + b'LocalVariableTable MethodParameters LineNumberTable')
        with self.assertRaises(ValueError):
            PATCH.patch(source, self.classes, self.root / 'candidate.jar')

    def test_home_overlay_is_limited_to_the_mapper_class(self):
        classes = self.root / 'home-classes'
        mapper = classes / HOME_CLASS
        mapper.parent.mkdir(parents=True)
        mapper.write_bytes(DATA)
        output = self.root / 'home.jar'
        report = PATCH.patch(self.source, classes, output, scope='home')
        self.assertEqual(report['changedEntries'], [HOME_CLASS])
        self.assertEqual(PATCH.verify_overlay(self.source, output, scope='home'), report)
        mapper.with_name('MovieMetadataMapper$Helper.class').write_bytes(DATA)
        with self.assertRaises(ValueError):
            PATCH.patch(self.source, classes, self.root / 'home-mixed.jar', scope='home')

    def test_home_overlay_scope_rejects_service_and_unknown_classes(self):
        self.assertTrue(PATCH.reviewed_class(HOME_CLASS, scope='home'))
        self.assertFalse(PATCH.reviewed_class(CLASS, scope='home'))
        with self.assertRaises(ValueError):
            PATCH.scope_rules('all')

    def test_overlay_verification_refuses_removed_or_changed_configuration(self):
        for remove in (False, True):
            output = self.root / ('removed.jar' if remove else 'changed.jar')
            with zipfile.ZipFile(self.source) as source, zipfile.ZipFile(output, 'w') as target:
                for name in source.namelist():
                    if name == 'application-prod.yml' and remove:
                        continue
                    target.writestr(name, b'changed' if name == 'application-prod.yml' else source.read(name))
            with self.subTest(remove=remove), self.assertRaises(ValueError):
                PATCH.verify_overlay(self.source, output)

    def test_duplicate_entries_are_rejected(self):
        import warnings
        with warnings.catch_warnings():
            warnings.simplefilter('ignore')
            with zipfile.ZipFile(self.source, 'a') as original:
                original.writestr(CLASS, b'duplicate')
        with self.assertRaises(ValueError):
            PATCH.patch(self.source, self.classes, self.root / 'candidate.jar')

    def test_recommendation_scope_cannot_include_research_or_snapshot_changes(self):
        recommendation = 'com/gying/movie/service/impl/CatalogRecommendationEngine.class'
        classes = self.root / 'recommendation-classes'
        target = classes / recommendation
        target.parent.mkdir(parents=True)
        target.write_bytes(DATA)
        output = self.root / 'recommendation.jar'
        report = PATCH.patch(self.source, classes, output, scope='recommendation')
        self.assertEqual(report['changedEntries'], [recommendation])
        self.assertEqual(PATCH.verify_overlay(self.source, output, scope='recommendation'), report)
        with self.assertRaises(ValueError):
            PATCH.verify_overlay(self.source, output)
        target.with_name('CatalogResearchService.class').write_bytes(DATA)
        with self.assertRaises(ValueError):
            PATCH.patch(self.source, classes, self.root / 'mixed.jar', scope='recommendation')

    def test_unknown_scope_does_not_expand_the_class_whitelist(self):
        with self.assertRaises(ValueError):
            PATCH.scope_rules('all')


if __name__ == '__main__':
    unittest.main()
