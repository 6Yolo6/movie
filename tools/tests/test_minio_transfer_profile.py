import copy
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest import mock


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'tools/maintenance'))
import minio_transfer_profile as PROFILE

SPEC = importlib.util.spec_from_file_location('transfer_test_worker', ROOT / 'tools/benchmarks/minio_seed_worker.py')
WORKER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(WORKER)


class MinioTransferProfileTest(unittest.TestCase):
    def manifest(self):
        directories = [{'role': role, 'path': '.', 'mtimeNs': 1000000000, 'allocatedBytes': 4096} for role in ('config', 'data')]
        directories.extend({'role': 'data', 'path': relative, 'mtimeNs': 1000000000, 'allocatedBytes': 4096}
                           for relative in ('.minio.sys', '.minio.sys/buckets', '.minio.sys/buckets/.bloomcycle.bin'))
        directories.extend({'role': 'data', 'path': 'image-' + str(index), 'mtimeNs': 1000000000, 'allocatedBytes': 4096}
                           for index in range(100))
        manifest = {'directories': sorted(directories, key=lambda row: (row['role'], row['path'])),
                    'files': [{'role': 'data', 'path': '.minio.sys/buckets/.bloomcycle.bin/xl.meta',
                               'bytes': 3, 'sha256': 'a' * 64, 'mtimeNs': 1000000000, 'allocatedBytes': 4096}]}
        manifest['inputSha256'] = WORKER.input_digest(manifest)
        return manifest

    def test_sample_is_deterministic_and_includes_checkpoint_parents(self):
        manifest = self.manifest()
        selected = PROFILE.select_input(manifest, 32, WORKER)
        self.assertEqual(selected, PROFILE.select_input(manifest, 32, WORKER))
        self.assertEqual(32, selected['sampledDirectories'])
        paths = {(row['role'], row['path']) for row in selected['directories']}
        self.assertIn(('data', '.minio.sys/buckets/.bloomcycle.bin'), paths)
        self.assertIn(('config', '.'), paths)
        self.assertLess(selected['allocationUpperBoundBytes'], PROFILE.DATA_BUDGET)

    def test_input_drift_missing_parent_and_unsafe_path_are_rejected(self):
        original = self.manifest()
        changed = copy.deepcopy(original)
        changed['files'][0]['bytes'] += 1
        with self.assertRaises(ValueError):
            PROFILE.select_input(changed, 32, WORKER)
        for change in ('missing-parent', 'unsafe-path'):
            changed = copy.deepcopy(original)
            if change == 'missing-parent':
                changed['directories'] = [row for row in changed['directories'] if row['path'] != '.minio.sys/buckets']
            else:
                changed['directories'][1]['path'] = '../outside'
            changed['inputSha256'] = WORKER.input_digest(changed)
            with self.subTest(change=change), self.assertRaises(ValueError):
                PROFILE.select_input(changed, 32, WORKER)

    def test_sample_and_checkpoint_sizes_remain_bounded(self):
        for count in (0, 31, 1025, True):
            with self.subTest(count=count), self.assertRaises(ValueError):
                PROFILE.select_input(self.manifest(), count, WORKER)
        changed = self.manifest()
        changed['files'][0]['bytes'] = 65537
        changed['inputSha256'] = WORKER.input_digest(changed)
        with self.assertRaises(ValueError):
            PROFILE.select_input(changed, 32, WORKER)

    def test_only_the_pinned_networkless_worker_is_owned(self):
        facts = {'Image': 'sha256:' + 'a' * 64, 'Config': {'Labels': {PROFILE.SEED.TASK_LABEL: PROFILE.TASK}},
                 'HostConfig': {'Privileged': False, 'PortBindings': {}, 'CapDrop': ['ALL'], 'PidsLimit': 128,
                                'ReadonlyRootfs': True, 'NanoCpus': 10 ** 9, 'Memory': 128 * 1024 ** 2, 'MemorySwap': 128 * 1024 ** 2,
                                'NetworkMode': 'none', 'SecurityOpt': ['no-new-privileges']}}
        with mock.patch.object(PROFILE.SEED.EXISTING, 'owned', return_value=facts):
            PROFILE.owned('fixture', 'b' * 12, facts['Image'])
        for field, value in (('NetworkMode', 'host'), ('Memory', 256 * 1024 ** 2), ('MemorySwap', 256 * 1024 ** 2), ('SecurityOpt', [])):
            changed = copy.deepcopy(facts)
            changed['HostConfig'][field] = value
            with self.subTest(field=field), mock.patch.object(PROFILE.SEED.EXISTING, 'owned', return_value=changed), self.assertRaises(ValueError):
                PROFILE.owned('fixture', 'b' * 12, facts['Image'])


if __name__ == '__main__':
    unittest.main()
