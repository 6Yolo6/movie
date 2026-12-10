import copy
import importlib.util
import os
from pathlib import Path
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'tools/maintenance'))
import minio_seed_profile as PROFILE

SPEC = importlib.util.spec_from_file_location('minio_seed_worker', ROOT / 'tools/benchmarks/minio_seed_worker.py')
WORKER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(WORKER)


class MinioSeedProfileTest(unittest.TestCase):
    def test_common_filesystem_time_matches_observed_9p_second_resolution(self):
        self.assertEqual(1000000000, WORKER.TIMESTAMP_QUANTUM_NS)

    def original(self):
        row = {'key': 'manual/fixture.webp', 'bytes': 3, 'sha256': 'a' * 64,
               'representation': {'contentType': 'image/webp', 'etag': 'b' * 32, 'modifiedMillis': 1234}}
        metadata = {**row['representation'], 'key': row['key'], 'bytes': row['bytes'],
                    'sha256': row['sha256'], 'blob': 'c' * 32 + '.blob'}
        return row, metadata

    def manifest(self):
        return {'files': [{'role': 'data', 'path': 'gying/manual/image/xl.meta', 'bytes': 3,
                           'sha256': 'a' * 64, 'mtimeNs': 1000, 'allocatedBytes': 4096}],
                'directories': [{'role': 'data', 'path': '.', 'mtimeNs': 1000, 'allocatedBytes': 4096}]}

    def facts(self):
        return {'Id': 'a' * 64, 'Image': 'sha256:' + 'b' * 64,
                'Config': {'Labels': {'com.gying.fixture': PROFILE.EXISTING.KIND, 'com.gying.fixture.run': 'c' * 12,
                                      PROFILE.TASK_LABEL: PROFILE.TASK}},
                'HostConfig': {'Privileged': False, 'PortBindings': {}, 'CapDrop': ['ALL'], 'PidsLimit': 128,
                               'ReadonlyRootfs': True, 'NanoCpus': 10 ** 9, 'Memory': 128 * 1024 ** 2,
                               'NetworkMode': 'none'}}

    def test_original_metadata_matches_the_frozen_representation(self):
        row, metadata = self.original()
        self.assertEqual(metadata['blob'], WORKER.validate_original_metadata(row, metadata))

    def test_original_blob_path_or_representation_drift_is_rejected(self):
        row, metadata = self.original()
        updates = ({'blob': '../outside.blob'}, {'blob': 'not-hex.blob'}, {'sha256': 'd' * 64},
                   {'contentType': 'image/jpeg'}, {'etag': 'd' * 32}, {'modifiedMillis': 1235}, {'bytes': 4})
        for update in updates:
            with self.subTest(update=update), self.assertRaises(ValueError):
                WORKER.validate_original_metadata(row, {**metadata, **update})

    def test_checkpoint_classification_keeps_primary_and_backup_state(self):
        for relative in ('.minio.sys/buckets/.bloomcycle.bin/xl.meta',
                         '.minio.sys/buckets/gying/.usage-cache.bin/xl.meta',
                         '.minio.sys/buckets/gying/.usage-cache.bin.bkp/xl.meta',
                         '.minio.sys/buckets/.background-heal.json/xl.meta'):
            self.assertTrue(WORKER.checkpoint_path('data', relative))
        self.assertFalse(WORKER.checkpoint_path('config', 'private.key'))
        self.assertFalse(WORKER.checkpoint_path('data', 'gying/manual/.usage-cache.bin/xl.meta'))
        self.assertFalse(WORKER.checkpoint_path('data', '.minio.sys/config/iam/xl.meta'))

    def test_input_digest_excludes_backing_allocation_not_payload_or_time(self):
        original = self.manifest()
        allocated = copy.deepcopy(original)
        allocated['files'][0]['allocatedBytes'] *= 2
        self.assertEqual(WORKER.input_digest(original), WORKER.input_digest(allocated))
        for field, value in (('bytes', 4), ('sha256', 'b' * 64), ('mtimeNs', 1100), ('path', 'other')):
            changed = copy.deepcopy(original)
            changed['files'][0][field] = value
            self.assertNotEqual(WORKER.input_digest(original), WORKER.input_digest(changed))

    def test_relative_seed_paths_cannot_escape_the_owned_root(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            self.assertEqual(root / 'inside/file', WORKER.safe_path(root, 'inside/file'))
            for relative in ('', '.', '../outside', '/outside', 'inside/../outside', 'inside//file'):
                with self.assertRaises(ValueError):
                    WORKER.safe_path(root, relative)

    def test_root_owner_marker_is_required(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            (root / WORKER.MARKER).write_text('a' * 12)
            WORKER.owned_root(root, 'a' * 12)
            with self.assertRaises(ValueError):
                WORKER.owned_root(root, 'b' * 12)

    @unittest.skipIf(os.name == 'nt', 'Owned POSIX file transfer is exercised by the full Linux fixture')
    def test_verified_copy_preserves_payload_and_common_timestamp(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'source'
            source.write_bytes(b'abc')
            row = {'bytes': 3, 'sha256': 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad', 'mtimeNs': 1000000000}
            WORKER.copy_verified(source, root / 'destination', row)
            self.assertEqual(b'abc', (root / 'destination').read_bytes())
            self.assertEqual(row['mtimeNs'], (root / 'destination').stat().st_mtime_ns)
            with self.assertRaises(ValueError):
                WORKER.copy_verified(source, root / 'destination', row)

    def test_only_the_pinned_bounded_fixture_can_be_controlled(self):
        facts = self.facts()
        original = PROFILE.EXISTING.owned
        try:
            PROFILE.EXISTING.owned = lambda identifier, run_id: facts
            PROFILE.owned('a' * 64, 'c' * 12, 'sha256:' + 'b' * 64)
            for field, value in (('Privileged', True), ('NetworkMode', 'host'), ('Memory', 512 * 1024 ** 2), ('CapDrop', [])):
                changed = self.facts()
                changed['HostConfig'][field] = value
                PROFILE.EXISTING.owned = lambda identifier, run_id: changed
                with self.assertRaises(ValueError):
                    PROFILE.owned('a' * 64, 'c' * 12, 'sha256:' + 'b' * 64)
        finally:
            PROFILE.EXISTING.owned = original

    def test_verification_input_mount_must_be_read_only(self):
        facts = {'Mounts': [{'Type': 'volume', 'Name': 'protected-copy', 'Destination': '/poster-copy', 'RW': False}]}
        PROFILE.validate_mounts(facts, {'/poster-copy': ('volume', 'protected-copy', False)})
        for update in ({'RW': True}, {'Name': 'production-data'}, {'Destination': '/data'}):
            changed = copy.deepcopy(facts)
            changed['Mounts'][0].update(update)
            with self.assertRaises(ValueError):
                PROFILE.validate_mounts(changed, {'/poster-copy': ('volume', 'protected-copy', False)})

    def test_desktop_bind_translation_preserves_exact_windows_target(self):
        facts = {'Mounts': [{'Type': 'bind', 'Source': '/run/desktop/mnt/host/e/fixture/data',
                             'Destination': '/destination-data', 'RW': True}]}
        PROFILE.validate_mounts(facts, {'/destination-data': ('bind', 'E:\\fixture\\data', True)})
        facts['Mounts'][0]['Source'] = '/run/desktop/mnt/host/e/production/data'
        with self.assertRaises(ValueError):
            PROFILE.validate_mounts(facts, {'/destination-data': ('bind', 'E:\\fixture\\data', True)})
        facts['Mounts'][0]['Source'] = '/other/e/fixture/data'
        with self.assertRaises(ValueError):
            PROFILE.validate_mounts(facts, {'/destination-data': ('bind', 'E:\\fixture\\data', True)})


if __name__ == '__main__':
    unittest.main()
