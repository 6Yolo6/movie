import copy
import importlib.util
import io
import json
import os
from pathlib import Path
import stat
import sys
import tempfile
import time
import tracemalloc
from types import SimpleNamespace
import unittest
from unittest import mock


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'tools/maintenance'))
import minio_seed_profile as PROFILE

SPEC = importlib.util.spec_from_file_location('minio_seed_worker', ROOT / 'tools/benchmarks/minio_seed_worker.py')
WORKER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(WORKER)


class MinioSeedProfileTest(unittest.TestCase):
    def audit_originals(self):
        prefixes = ('mv', 'tv', 'ac', 'tmdb', 'manual')
        formats = (('webp', 'image/webp'), ('jpg', 'image/jpeg'), ('png', 'image/png'), ('avif', 'image/avif'))
        return [{'key': prefixes[index % len(prefixes)] + '/image-' + str(index) + '.' + formats[index % len(formats)][0],
                 'bytes': 1000 * (index + 1), 'sha256': 'a' * 64,
                 'representation': {'contentType': formats[index % len(formats)][1], 'etag': 'b' * 32, 'modifiedMillis': 1234}}
                for index in range(160)]

    def test_original_image_manifest_is_bound_to_the_complete_immutable_copy_receipt(self):
        originals = self.audit_originals()
        receipt = {'complete': True, 'sourceReadOnly': True, 'productionChanged': False,
                   'sourceListingUnchanged': True, 'sourceRuntimeUnchanged': True,
                   'copiedObjects': len(originals), 'sourceObjects': len(originals),
                   'copiedBytes': sum(row['bytes'] for row in originals), 'sourceBytes': sum(row['bytes'] for row in originals)}
        self.assertEqual(PROFILE.EXISTING.full_copy_samples(originals), PROFILE.verified_original_samples(receipt, originals))
        for name, value in (('copiedObjects', 128), ('sourceObjects', 128), ('copiedBytes', 1), ('sourceBytes', 1),
                            ('copiedObjects', True), ('sourceBytes', None), ('complete', False), ('sourceReadOnly', False),
                            ('sourceListingUnchanged', False), ('sourceRuntimeUnchanged', False), ('productionChanged', True)):
            with self.subTest(name=name, value=value), self.assertRaises(ValueError):
                PROFILE.verified_original_samples({**receipt, name: value}, originals)

    def test_full_copy_manifest_cannot_be_silently_truncated_or_have_its_bytes_changed(self):
        originals = self.audit_originals()
        receipt = {'complete': True, 'sourceReadOnly': True, 'productionChanged': False,
                   'sourceListingUnchanged': True, 'sourceRuntimeUnchanged': True,
                   'copiedObjects': len(originals), 'sourceObjects': len(originals),
                   'copiedBytes': sum(row['bytes'] for row in originals), 'sourceBytes': sum(row['bytes'] for row in originals)}
        with self.assertRaises(ValueError):
            PROFILE.verified_original_samples(receipt, originals[:128])
        changed = copy.deepcopy(originals)
        changed[0]['bytes'] += 1
        with self.assertRaises(ValueError):
            PROFILE.verified_original_samples(receipt, changed)

    def test_bounded_file_cost_selection_is_deterministic_complete_in_shape_and_does_not_mutate_input(self):
        originals = self.audit_originals()
        frozen = copy.deepcopy(originals)
        selected = PROFILE.bounded_audit_samples(originals, 128)
        self.assertEqual(128, len(selected))
        self.assertEqual(selected, PROFILE.bounded_audit_samples(originals, 128))
        self.assertEqual(frozen, originals)
        self.assertEqual(sorted(row['key'] for row in selected), [row['key'] for row in selected])
        self.assertEqual({row['key'].split('/')[0] for row in originals}, {row['key'].split('/')[0] for row in selected})
        self.assertEqual({row['representation']['contentType'] for row in originals},
                         {row['representation']['contentType'] for row in selected})
        self.assertEqual(min(row['bytes'] for row in originals), min(row['bytes'] for row in selected))
        self.assertEqual(max(row['bytes'] for row in originals), max(row['bytes'] for row in selected))
        self.assertLessEqual(sum(row['bytes'] for row in selected), WORKER.AUDIT_INPUT_BUDGET)

    def test_bounded_file_cost_selection_rejects_count_namespace_representation_and_input_size_drift(self):
        for count in (0, 31, 129, True, '32'):
            with self.subTest(count=count), self.assertRaises(ValueError):
                PROFILE.bounded_audit_samples(self.audit_originals(), count)
        for change in ('missing', 'duplicate', 'escape', 'mime', 'bytes'):
            originals = self.audit_originals()
            if change == 'missing':
                originals = originals[:31]
            elif change == 'duplicate':
                originals[1]['key'] = originals[0]['key']
            elif change == 'escape':
                originals[0]['key'] = 'mv/../outside.webp'
            elif change == 'mime':
                originals[0]['representation']['contentType'] = 'text/plain'
            else:
                for row in originals:
                    row['bytes'] = 1024 ** 2
            with self.subTest(change=change), self.assertRaises(ValueError):
                PROFILE.bounded_audit_samples(originals, 32)

    def test_bounded_file_cost_scope_keeps_full_limits_unchanged_and_cannot_raise_the_budget(self):
        self.assertEqual((2 * 1024 ** 3, 1800), WORKER.fixture_limits({}))
        self.assertEqual((2 * 1024 ** 3, 1800), WORKER.fixture_limits({'inputScope': 'full-originals'}))
        self.assertEqual((128 * 1024 ** 2, 180), WORKER.fixture_limits({'inputScope': 'bounded-seed-files'}))
        self.assertEqual((128 * 1024 ** 2, 180), WORKER.fixture_limits(
            {'inputScope': 'bounded-seed-files', 'dataBudgetBytes': 64 * 1024 ** 3, 'phaseBudgetSeconds': 9999}))
        with self.assertRaises(ValueError):
            WORKER.fixture_limits({'inputScope': 'unbounded'})

    def test_bounded_completion_never_claims_full_input_proof(self):
        self.assertTrue(PROFILE.full_input_proven('full-originals', True, 160, 160))
        for scope, completed, original_count, selected_count in (
                ('bounded-seed-files', True, 128, 128), ('bounded-seed-files', True, 18359, 128),
                ('full-originals', False, 160, 160), ('full-originals', True, 160, 128),
                ('full-originals', 1, 160, 160), ('unknown', True, 160, 160)):
            with self.subTest(scope=scope, completed=completed, selected_count=selected_count):
                self.assertFalse(PROFILE.full_input_proven(scope, completed, original_count, selected_count))

    def test_seed_file_cost_groups_separate_checkpoints_internal_state_and_object_size_bands(self):
        cases = (('data', '.minio.sys/buckets/.bloomcycle.bin/xl.meta', 3, 'checkpoint:le4k'),
                 ('config', 'config.json', 4096, 'internal:le4k'),
                 ('data', '.minio.sys/config/file', 65536, 'internal:le64k'),
                 ('data', 'gying/mv/image/xl.meta', 65537, 'object:le128k'),
                 ('data', 'gying/mv/image/part.1', 131073, 'object:gt128k'))
        for role, relative, size, expected in cases:
            with self.subTest(expected=expected):
                self.assertEqual(expected, WORKER.seed_file_group({'role': role, 'path': relative, 'bytes': size}))
        for size in (-1, True, 1.5):
            with self.subTest(size=size), self.assertRaises(ValueError):
                WORKER.seed_file_group({'role': 'data', 'path': 'file', 'bytes': size})

    def test_production_identity_receipt_does_not_export_environment_or_inspect_payloads(self):
        facts = {'Id': 'a' * 64, 'Image': 'sha256:' + 'b' * 64,
                 'State': {'StartedAt': 'fixture-start', 'Running': True}, 'Config': {'Env': ['FIXTURE_SECRET=fixture-not-real']}}
        with mock.patch.object(PROFILE.EXISTING, 'inspect', return_value=facts):
            receipt = PROFILE.production_identities()
        self.assertEqual(4, len(receipt))
        self.assertTrue(all(set(row) == {'Id', 'Image', 'StartedAt', 'Running'} for row in receipt.values()))

    @unittest.skipIf(os.name == 'nt', 'Stopped seed snapshot uses the bounded Linux filesystem fixture')
    def test_file_cost_snapshot_preserves_all_input_without_claiming_scanner_replay(self):
        with tempfile.TemporaryDirectory() as directory:
            parent = Path(directory).resolve()
            roots, _ = self.audit_fixture(parent)
            work = parent / 'work'
            work.mkdir()
            def fixture_path(value):
                return work / value.removeprefix('/work/') if isinstance(value, str) and value.startswith('/work/') else Path(value)
            with mock.patch.object(WORKER, 'NATIVE', roots), mock.patch.object(WORKER, 'Path', new=fixture_path):
                with self.assertRaises(ValueError):
                    WORKER.snapshot({'runId': 'a' * 12})
                self.assertFalse((work / 'seed-manifest.json').exists())
                result = WORKER.snapshot({'runId': 'a' * 12, 'inputScope': 'bounded-seed-files'})
            self.assertFalse(result['completeCheckpointShapePresent'])
            self.assertEqual(0, result['checkpointFiles'])
            manifest = json.loads((work / 'seed-manifest.json').read_text())
            self.assertEqual(2, len(manifest['files']))
            self.assertEqual(manifest['inputSha256'], WORKER.input_digest(WORKER.inventory(roots, 'a' * 12)))

    def test_common_filesystem_time_matches_observed_9p_second_resolution(self):
        self.assertEqual(1000000000, WORKER.TIMESTAMP_QUANTUM_NS)

    def test_worker_cgroup_budget_cannot_hide_swap(self):
        values = {'memory.max': str(128 * 1024 ** 2), 'memory.swap.max': '0',
                  'memory.events': 'oom 0\noom_kill 0\n', 'memory.peak': '12345'}
        with mock.patch.object(WORKER.Path, 'read_text', new=lambda path: values[path.name]):
            self.assertEqual(0, WORKER.fixture_resources()['swapMaxBytes'])
            values['memory.swap.max'] = '1'
            with self.assertRaises(ValueError):
                WORKER.fixture_resources()

    def test_host_storage_counts_vhdx_and_destination_growth_without_offsetting_freed_bytes(self):
        before = {'vhdx': {'docker.vhdx': {'allocatedBytes': 1000}}, 'destinationVolumeFreeBytes': 9000}
        current = {'vhdx': {'docker.vhdx': {'allocatedBytes': 1600}}, 'destinationVolumeFreeBytes': 8600}
        self.assertEqual(1000, PROFILE.host_storage_growth(before, current))
        current['vhdx']['docker.vhdx']['allocatedBytes'] = 800
        self.assertEqual(400, PROFILE.host_storage_growth(before, current))
        current['vhdx'] = {'other.vhdx': {'allocatedBytes': 1000}}
        with self.assertRaises(ValueError):
            PROFILE.host_storage_growth(before, current)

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
                               'ReadonlyRootfs': True, 'NanoCpus': 10 ** 9, 'Memory': 128 * 1024 ** 2, 'MemorySwap': 128 * 1024 ** 2,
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

    def test_s3_readback_requires_matching_content_mime_and_etag_and_releases_the_connection(self):
        row, _ = self.original()
        row['sha256'] = WORKER.hashlib.sha256(b'abc').hexdigest()
        for update in ({}, {'ETag': 'wrong'}, {'Content-Type': 'image/jpeg'}):
            response = io.BytesIO(b'abc')
            response.headers = {'Content-Type': row['representation']['contentType'], 'ETag': '"' + row['representation']['etag'] + '"', **update}
            response.release_conn = mock.Mock()
            connection = mock.Mock()
            connection.get_object.return_value = response
            with self.subTest(update=update):
                if update:
                    with self.assertRaises(ValueError):
                        WORKER.verify_object(connection, row)
                else:
                    WORKER.verify_object(connection, row)
                self.assertTrue(response.closed)
                response.release_conn.assert_called_once()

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

    def test_incremental_input_digest_matches_the_existing_json_byte_contract(self):
        original = self.manifest()
        unicode_manifest = copy.deepcopy(original)
        unicode_manifest['files'][0]['path'] = '目录/海报"🚀.bin'
        for manifest in ({'directories': [], 'files': []}, original, unicode_manifest):
            selected = {'files': [{name: row[name] for name in ('role', 'path', 'bytes', 'sha256', 'mtimeNs')} for row in manifest['files']],
                        'directories': [{name: row[name] for name in ('role', 'path', 'mtimeNs')} for row in manifest['directories']]}
            expected = WORKER.hashlib.sha256(json.dumps(selected, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
            self.assertEqual(expected, WORKER.input_digest(manifest))

    def test_complete_audit_rejects_bad_expected_input_before_reading_the_filesystem(self):
        for change in ('duplicate-directory', 'duplicate-file', 'escape', 'digest'):
            manifest = self.manifest()
            if change == 'duplicate-directory':
                manifest['directories'].append(dict(manifest['directories'][0]))
            elif change == 'duplicate-file':
                manifest['files'].append(dict(manifest['files'][0]))
            elif change == 'escape':
                manifest['files'][0]['path'] = '../outside'
            manifest['inputSha256'] = '0' * 64 if change == 'digest' else WORKER.input_digest(manifest)
            with self.subTest(change=change), mock.patch.object(WORKER, 'owned_root', side_effect=AssertionError('Filesystem must not be read')):
                with self.assertRaises(ValueError):
                    WORKER.verify_complete_input({'data': ROOT}, 'a' * 12, manifest)

    def audit_fixture(self, parent):
        roots = {role: parent / role for role in ('data', 'config')}
        for root in roots.values():
            root.mkdir()
            (root / WORKER.MARKER).write_text('a' * 12)
        (roots['data'] / 'empty').mkdir()
        (roots['data'] / 'inside').mkdir()
        (roots['data'] / 'inside/image').write_bytes(b'abc')
        (roots['config'] / 'config.json').write_bytes(b'{}')
        manifest = WORKER.inventory(roots, 'a' * 12, normalize=True)
        manifest['inputSha256'] = WORKER.input_digest(manifest)
        return roots, manifest

    @unittest.skipIf(os.name == 'nt', 'Full content audit uses the bounded Linux filesystem fixture')
    def test_complete_audit_checks_every_file_and_empty_directory_without_materializing_another_inventory(self):
        with tempfile.TemporaryDirectory() as directory:
            roots, manifest = self.audit_fixture(Path(directory).resolve())
            progress = {}
            result = WORKER.verify_complete_input(roots, 'a' * 12, manifest, progress)
            self.assertTrue(result['fullContentAndNamespaceVerified'])
            self.assertEqual(len(manifest['files']), result['files'])
            self.assertEqual(len(manifest['directories']), result['directories'])
            self.assertEqual(manifest['allocatedBytes'], result['allocatedBytes'])
            self.assertEqual(manifest['payloadBytes'], result['payloadBytes'])
            self.assertEqual(result['files'], progress['auditedFiles'])
            self.assertEqual(result['files'], sum(group['files'] for group in result['fileAuditCosts'].values()))
            self.assertEqual(result['payloadBytes'], sum(group['bytes'] for group in result['fileAuditCosts'].values()))
            self.assertEqual(result['files'], sum(group['operations']['openHashAndStat']['calls']
                                                  for group in result['fileAuditCosts'].values()))

    @unittest.skipIf(os.name == 'nt', 'Combined directory restoration requires the bounded Linux fixture')
    def test_combined_audit_restores_all_directory_times_without_another_walk_or_original_mutation(self):
        with tempfile.TemporaryDirectory() as directory:
            parent = Path(directory).resolve()
            roots, manifest = self.audit_fixture(parent)
            frozen = copy.deepcopy(manifest)
            original = parent / 'original'
            original.write_bytes(b'protected original')
            before = original.stat()
            for row in manifest['directories']:
                path = roots[row['role']] if row['path'] == '.' else roots[row['role']] / row['path']
                os.utime(path, ns=(2000000000, 2000000000))
            bounds = {(row['role'], row['path']): row['allocatedBytes'] + 8192 for row in manifest['directories']}
            progress = {}
            with mock.patch.object(WORKER.os, 'walk', side_effect=AssertionError('Anchored audit must not repeat a path walk')), \
                    mock.patch.object(WORKER, 'inventory', side_effect=AssertionError('Audit must not allocate another complete inventory')):
                result = WORKER.verify_complete_input(roots, 'a' * 12, manifest, progress,
                                                      directory_api='anchored', restore_directory_times=True, directory_bounds=bounds)
            self.assertTrue(result['directoryTimesRestored'])
            self.assertEqual(len(manifest['directories']), result['directories'])
            self.assertEqual(len(manifest['files']), result['files'])
            self.assertEqual(result['directories'], progress['auditedDirectories'])
            self.assertEqual(result['fileAuditCosts'], progress['fileAuditCosts'])
            for operation in ('open', 'hashAndStat'):
                self.assertEqual(result['files'], sum(group['operations'][operation]['calls']
                                                      for group in result['fileAuditCosts'].values()))
            self.assertEqual(manifest['inputSha256'], WORKER.input_digest(WORKER.inventory(roots, 'a' * 12)))
            self.assertEqual(frozen, manifest)
            after = original.stat()
            self.assertEqual((before.st_ino, before.st_size, before.st_mtime_ns), (after.st_ino, after.st_size, after.st_mtime_ns))
            self.assertEqual(b'protected original', original.read_bytes())

    @unittest.skipIf(os.name == 'nt', 'Combined directory restoration requires the bounded Linux fixture')
    def test_combined_audit_does_not_relax_content_time_namespace_or_regular_file_checks(self):
        changes = ('bytes', 'file-time', 'extra-file', 'extra-directory', 'missing-file', 'missing-directory',
                   'file-link', 'directory-link', 'fifo')
        for change in changes:
            with self.subTest(change=change), tempfile.TemporaryDirectory() as directory:
                parent = Path(directory).resolve()
                roots, manifest = self.audit_fixture(parent)
                target = roots['data'] / 'inside/image'
                outside = parent / 'outside'
                outside.mkdir()
                original = outside / 'image'
                original.write_bytes(b'protected original')
                before = outside.stat()
                if change == 'bytes':
                    target.write_bytes(b'xyz')
                    row = next(row for row in manifest['files'] if row['path'] == 'inside/image')
                    os.utime(target, ns=(row['mtimeNs'], row['mtimeNs']))
                elif change == 'file-time':
                    os.utime(target, ns=(2000000000, 2000000000))
                elif change == 'extra-file':
                    (roots['data'] / 'extra').write_bytes(b'abc')
                elif change == 'extra-directory':
                    (roots['data'] / 'extra').mkdir()
                elif change == 'missing-file':
                    target.unlink()
                elif change == 'missing-directory':
                    (roots['data'] / 'empty').rmdir()
                elif change == 'directory-link':
                    (roots['data'] / 'empty').rmdir()
                    (roots['data'] / 'empty').symlink_to(outside, target_is_directory=True)
                else:
                    target.unlink()
                    if change == 'file-link':
                        target.symlink_to(original)
                    else:
                        os.mkfifo(target)
                with self.assertRaises((ValueError, OSError)):
                    WORKER.verify_complete_input(roots, 'a' * 12, manifest,
                                                 directory_api='anchored', restore_directory_times=True)
                self.assertEqual(before.st_mtime_ns, outside.stat().st_mtime_ns)
                self.assertEqual(b'protected original', original.read_bytes())

    @unittest.skipIf(os.name == 'nt', 'Anchored verification requires the bounded Linux fixture')
    def test_anchored_pure_verification_rejects_directory_time_drift_without_restoring_it(self):
        with tempfile.TemporaryDirectory() as directory:
            roots, manifest = self.audit_fixture(Path(directory).resolve())
            target = roots['data'] / 'empty'
            os.utime(target, ns=(2000000000, 2000000000))
            with self.assertRaises(ValueError):
                WORKER.verify_complete_input(roots, 'a' * 12, manifest, directory_api='anchored')
            self.assertEqual(2000000000, target.stat().st_mtime_ns)

    @unittest.skipIf(os.name == 'nt', 'Combined directory restoration requires the bounded Linux fixture')
    def test_combined_audit_retains_allocation_and_deadline_gates(self):
        with tempfile.TemporaryDirectory() as directory:
            roots, manifest = self.audit_fixture(Path(directory).resolve())
            bounds = {(row['role'], row['path']): 0 for row in manifest['directories']}
            original_stat = WORKER.os.fstat
            def allocated_directory(descriptor):
                info = original_stat(descriptor)
                return SimpleNamespace(st_mode=info.st_mode, st_mtime_ns=info.st_mtime_ns, st_blocks=8) if stat.S_ISDIR(info.st_mode) else info
            with mock.patch.object(WORKER.os, 'fstat', new=allocated_directory), self.assertRaises(ValueError):
                WORKER.verify_complete_input(roots, 'a' * 12, manifest, directory_api='anchored',
                                             restore_directory_times=True, directory_bounds=bounds)
            with mock.patch.object(WORKER.os, 'utime', side_effect=AssertionError('Expired audit must not mutate the fixture')):
                with self.assertRaises(TimeoutError):
                    WORKER.verify_complete_input(roots, 'a' * 12, manifest, deadline=time.monotonic() - 1,
                                                 directory_api='anchored', restore_directory_times=True)
            clock = [0]
            original_hash = WORKER.file_hash_descriptor
            def expire_after_hash(descriptor):
                result = original_hash(descriptor)
                clock[0] = 2
                return result
            with mock.patch.object(WORKER.time, 'monotonic', new=lambda: clock[0]), \
                    mock.patch.object(WORKER, 'file_hash_descriptor', new=expire_after_hash):
                with self.assertRaises(TimeoutError):
                    WORKER.verify_complete_input(roots, 'a' * 12, manifest, deadline=1,
                                                 directory_api='anchored', restore_directory_times=True)

    def test_combined_audit_requires_anchored_owned_roots_and_valid_frozen_input(self):
        manifest = self.manifest()
        manifest['inputSha256'] = WORKER.input_digest(manifest)
        with mock.patch.object(WORKER, 'owned_root', side_effect=AssertionError('Invalid input must not read the filesystem')):
            with self.assertRaises(ValueError):
                WORKER.verify_complete_input({'data': ROOT}, 'a' * 12, manifest, restore_directory_times=True)
            manifest['inputSha256'] = '0' * 64
            with self.assertRaises(ValueError):
                WORKER.verify_complete_input({'data': ROOT}, 'a' * 12, manifest,
                                             directory_api='anchored', restore_directory_times=True)

    @unittest.skipIf(os.name == 'nt', 'Full content audit uses the bounded Linux filesystem fixture')
    def test_complete_audit_rejects_byte_time_namespace_and_missing_input_drift(self):
        for change in ('bytes', 'file-time', 'directory-time', 'extra-file', 'extra-directory', 'missing-file', 'missing-directory'):
            with self.subTest(change=change), tempfile.TemporaryDirectory() as directory:
                roots, manifest = self.audit_fixture(Path(directory).resolve())
                target = roots['data'] / 'inside/image'
                if change == 'bytes':
                    target.write_bytes(b'xyz')
                    row = next(row for row in manifest['files'] if row['path'] == 'inside/image')
                    os.utime(target, ns=(row['mtimeNs'], row['mtimeNs']))
                elif change == 'file-time':
                    os.utime(target, ns=(2000000000, 2000000000))
                elif change == 'directory-time':
                    os.utime(roots['data'] / 'empty', ns=(2000000000, 2000000000))
                elif change == 'extra-file':
                    (roots['data'] / 'extra').write_bytes(b'abc')
                elif change == 'extra-directory':
                    (roots['data'] / 'extra').mkdir()
                elif change == 'missing-file':
                    target.unlink()
                else:
                    (roots['data'] / 'empty').rmdir()
                if change != 'directory-time':
                    for row in reversed(manifest['directories']):
                        path = roots[row['role']] if row['path'] == '.' else roots[row['role']] / row['path']
                        if path.exists():
                            os.utime(path, ns=(row['mtimeNs'], row['mtimeNs']))
                with self.assertRaises(ValueError):
                    WORKER.verify_complete_input(roots, 'a' * 12, manifest)

    @unittest.skipIf(os.name == 'nt', 'Full content audit uses the bounded Linux filesystem fixture')
    def test_complete_audit_rejects_unexpected_directory_links_and_expired_deadlines(self):
        with tempfile.TemporaryDirectory() as directory:
            parent = Path(directory).resolve()
            roots, manifest = self.audit_fixture(parent)
            outside = parent / 'outside'
            outside.mkdir()
            (roots['data'] / 'link').symlink_to(outside, target_is_directory=True)
            for row in reversed(manifest['directories']):
                path = roots[row['role']] if row['path'] == '.' else roots[row['role']] / row['path']
                os.utime(path, ns=(row['mtimeNs'], row['mtimeNs']))
            with self.assertRaises(ValueError):
                WORKER.verify_complete_input(roots, 'a' * 12, manifest)
            (roots['data'] / 'link').unlink()
            with self.assertRaises(TimeoutError):
                WORKER.verify_complete_input(roots, 'a' * 12, manifest, deadline=time.monotonic() - 1)

    def test_full_manifest_shape_audit_has_bounded_additional_memory(self):
        file_count, directory_count = 19675, 40413
        names = ['folder-' + str(index).zfill(5) for index in range(directory_count - 2)]
        directories = [{'role': role, 'path': '.', 'mtimeNs': 1000000000, 'allocatedBytes': 4096} for role in ('config', 'data')]
        directories.extend({'role': 'data', 'path': name, 'mtimeNs': 1000000000, 'allocatedBytes': 4096} for name in names)
        digest = WORKER.hashlib.sha256(b'abc').hexdigest()
        files = [{'role': 'data', 'path': name + '/file', 'bytes': 3, 'sha256': digest,
                  'mtimeNs': 1000000000, 'allocatedBytes': 4096} for name in names[:file_count]]
        manifest = {'directories': directories, 'files': files}
        manifest['inputSha256'] = WORKER.input_digest(manifest)
        directory_info = SimpleNamespace(st_mode=stat.S_IFDIR, st_mtime_ns=1000000000, st_blocks=8)
        file_info = SimpleNamespace(st_size=3, st_mtime_ns=1000000000, st_blocks=8)
        with tempfile.TemporaryDirectory() as directory:
            roots = {role: Path(directory).resolve() / role for role in ('data', 'config')}
            def walk(root, followlinks=False):
                if root == roots['config']:
                    yield str(root), [], []
                    return
                yield str(root), names, []
                for index, name in enumerate(names):
                    yield str(root / name), [], ['file'] if index < file_count else []
            with mock.patch.object(WORKER, 'owned_root', new=lambda root, run_id: None), \
                    mock.patch.object(WORKER.os, 'walk', new=walk), \
                    mock.patch.object(WORKER.Path, 'lstat', new=lambda path: directory_info), \
                    mock.patch.object(WORKER, 'file_hash', new=lambda path: (digest, file_info)):
                tracemalloc.start()
                try:
                    result = WORKER.verify_complete_input(roots, 'a' * 12, manifest)
                    _, peak = tracemalloc.get_traced_memory()
                finally:
                    tracemalloc.stop()
            self.assertEqual(file_count, result['files'])
            self.assertEqual(directory_count, result['directories'])
            self.assertEqual(file_count, sum(group['files'] for group in result['fileAuditCosts'].values()))
            self.assertLess(peak, 32 * 1024 ** 2)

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
            (root / WORKER.MARKER).write_text('a' * 100000)
            with self.assertRaises(ValueError):
                WORKER.owned_root(root, 'a' * 12)

    def test_seed_root_must_be_absolute_and_parent_must_be_a_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            (root / 'file').write_bytes(b'abc')
            with self.assertRaises(ValueError):
                WORKER.safe_path(root, 'file/child')
            with self.assertRaises(ValueError):
                WORKER.safe_path(Path('relative-root'), 'inside')

    @unittest.skipIf(os.name == 'nt', 'Symlink guards require the bounded Linux fixture')
    def test_seed_links_are_rejected_at_every_depth_including_the_root(self):
        with tempfile.TemporaryDirectory() as directory:
            parent = Path(directory).resolve()
            root = parent / 'root'
            root.mkdir()
            outside = parent / 'outside'
            outside.mkdir()
            (root / 'inside').mkdir()
            (root / 'inside/file').write_bytes(b'abc')
            (root / 'escape').symlink_to(outside, target_is_directory=True)
            (root / 'internal').symlink_to(root / 'inside', target_is_directory=True)
            (root / 'inside/link').symlink_to(root / 'inside/file')
            (parent / 'root-link').symlink_to(root, target_is_directory=True)
            for relative in ('escape/child', 'internal/file', 'inside/link'):
                with self.subTest(relative=relative), self.assertRaises(ValueError):
                    WORKER.safe_path(root, relative)
            with self.assertRaises(ValueError):
                WORKER.safe_path(parent / 'root-link', 'inside/file')
            self.assertEqual(root / 'new/child', WORKER.safe_path(root, 'new/child'))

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

    @unittest.skipIf(os.name == 'nt', 'Kernel-anchored paths require the bounded Linux fixture')
    def test_anchored_directories_and_copy_preserve_the_verified_input(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            (root / WORKER.MARKER).write_text('a' * 12)
            source = root / 'source'
            source.write_bytes(b'abc')
            os.utime(source, ns=(1000000000, 1000000000))
            row = {'bytes': 3, 'sha256': 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad', 'mtimeNs': 1000000000}
            with WORKER.AnchoredRoot(root, 'a' * 12) as anchored:
                anchored.mkdir('nested')
                anchored.mkdir('nested/deep')
                anchored.copy_from(source, 'nested/deep/file', row)
                self.assertEqual(b'abc', (root / 'nested/deep/file').read_bytes())
                self.assertEqual(row['mtimeNs'], anchored.set_directory_time('nested/deep', row['mtimeNs']).st_mtime_ns)
                with self.assertRaises(ValueError):
                    anchored.copy_from(source, 'nested/deep/file', row)
                changed = {**row, 'sha256': 'b' * 64}
                with self.assertRaises(ValueError):
                    anchored.copy_from(source, 'nested/deep/invalid', changed)
                self.assertFalse((root / 'nested/deep/invalid.seed-copy').exists())
                self.assertFalse((root / 'nested/deep/invalid').exists())
            self.assertIsNone(anchored.descriptor)

    @unittest.skipIf(os.name == 'nt', 'Kernel-anchored paths require the bounded Linux fixture')
    def test_anchored_paths_reject_links_and_escape_without_following_them(self):
        with tempfile.TemporaryDirectory() as directory:
            parent = Path(directory).resolve()
            root = parent / 'root'
            root.mkdir()
            (root / WORKER.MARKER).write_text('a' * 12)
            outside = parent / 'outside'
            outside.mkdir()
            (root / 'link').symlink_to(outside, target_is_directory=True)
            (root / 'inside').mkdir()
            (root / 'internal').symlink_to(root / 'inside', target_is_directory=True)
            with WORKER.AnchoredRoot(root, 'a' * 12) as anchored:
                for relative in ('../outside', '/outside', 'inside/../outside', 'inside//child'):
                    with self.subTest(relative=relative), self.assertRaises(ValueError):
                        anchored.open_directory(relative)
                for relative in ('link', 'link/child', 'internal'):
                    with self.subTest(relative=relative), self.assertRaises(OSError):
                        anchored.open_directory(relative)
                with self.assertRaises(OSError):
                    anchored.mkdir('link/child')
                self.assertFalse((outside / 'child').exists())

    @unittest.skipIf(os.name == 'nt', 'Nonblocking regular-file guards require the bounded Linux fixture')
    def test_seed_file_hash_rejects_fifo_without_waiting_for_a_writer(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'fifo'
            os.mkfifo(path)
            with self.assertRaises(ValueError):
                WORKER.file_hash(path)

    @unittest.skipIf(os.name == 'nt', 'Complete anchored transfer requires the bounded Linux fixture')
    def test_complete_anchored_transfer_restores_all_directory_times_and_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            parent = Path(directory).resolve()
            native = {role: parent / ('native-' + role) for role in ('data', 'config')}
            destination = {role: parent / ('destination-' + role) for role in ('data', 'config')}
            for root in [*native.values(), *destination.values()]:
                root.mkdir()
                (root / WORKER.MARKER).write_text('a' * 12)
            (native['data'] / 'nested').mkdir()
            (native['data'] / 'nested/empty').mkdir()
            (native['data'] / 'nested/file').write_bytes(b'abc' * 10000)
            (native['config'] / 'config.json').write_bytes(b'{}')
            manifest = WORKER.inventory(native, 'a' * 12, normalize=True)
            manifest['inputSha256'] = WORKER.input_digest(manifest)
            Path('/work/seed-manifest.json').write_text(json.dumps(manifest))
            with mock.patch.object(WORKER, 'NATIVE', native), mock.patch.object(WORKER, 'DESTINATION', destination):
                result = WORKER.transfer({'runId': 'a' * 12, 'directoryApi': 'anchored'})
            self.assertTrue(result['inputEqual'])
            self.assertEqual(manifest['inputSha256'], WORKER.input_digest(WORKER.inventory(destination, 'a' * 12)))
            self.assertFalse((native['data'] / 'nested/file').exists())
            self.assertFalse((native['config'] / 'config.json').exists())
            self.assertEqual(b'abc' * 10000, (destination['data'] / 'nested/file').read_bytes())
            self.assertTrue(all(stage['completed'] for stage in result['stages'].values()))
            self.assertIn('restoreAndAudit', result['stages'])
            self.assertNotIn('metadata', result['stages'])

    @unittest.skipIf(os.name == 'nt', 'Combined checkpoint replay requires the bounded Linux fixture')
    def test_checkpoint_replay_restores_complete_input_with_combined_directory_validation(self):
        with tempfile.TemporaryDirectory() as directory:
            parent = Path(directory).resolve()
            roots, _ = self.audit_fixture(parent)
            checkpoint = roots['data'] / '.minio.sys/buckets/.bloomcycle.bin/xl.meta'
            checkpoint.parent.mkdir(parents=True)
            checkpoint.write_bytes(b'scanner checkpoint')
            manifest = WORKER.inventory(roots, 'a' * 12, normalize=True)
            manifest['inputSha256'] = WORKER.input_digest(manifest)
            work = parent / 'work'
            work.mkdir()
            (work / 'seed-manifest.json').write_text(json.dumps(manifest))
            row = next(row for row in manifest['files'] if WORKER.checkpoint_path(row['role'], row['path']))
            WORKER.copy_verified(checkpoint, work / 'checkpoint' / row['role'] / row['path'], row)
            original = (roots['data'] / 'inside/image').stat()
            def fixture_path(value):
                return work / value.removeprefix('/work/') if isinstance(value, str) and value.startswith('/work/') else Path(value)
            with mock.patch.object(WORKER, 'DESTINATION', roots), mock.patch.object(WORKER, 'Path', new=fixture_path):
                result = WORKER.restore({'runId': 'a' * 12, 'directoryApi': 'anchored'})
            self.assertTrue(result['checkpointMismatchDetected'])
            self.assertTrue(result['completeInputRestored'])
            self.assertEqual(manifest['inputSha256'], WORKER.input_digest(WORKER.inventory(roots, 'a' * 12)))
            self.assertEqual(original.st_mtime_ns, (roots['data'] / 'inside/image').stat().st_mtime_ns)
            self.assertEqual(b'abc', (roots['data'] / 'inside/image').read_bytes())

    @unittest.skipIf(os.name == 'nt', 'Complete anchored transfer requires the bounded Linux fixture')
    def test_failed_anchored_copy_keeps_the_native_seed_file(self):
        with tempfile.TemporaryDirectory() as directory:
            parent = Path(directory).resolve()
            native = {role: parent / ('native-' + role) for role in ('data', 'config')}
            destination = {role: parent / ('destination-' + role) for role in ('data', 'config')}
            for root in [*native.values(), *destination.values()]:
                root.mkdir()
                (root / WORKER.MARKER).write_text('a' * 12)
            source = native['data'] / 'file'
            source.write_bytes(b'abc')
            manifest = WORKER.inventory(native, 'a' * 12, normalize=True)
            manifest['inputSha256'] = WORKER.input_digest(manifest)
            Path('/work/seed-manifest.json').write_text(json.dumps(manifest))
            with mock.patch.object(WORKER, 'NATIVE', native), mock.patch.object(WORKER, 'DESTINATION', destination), mock.patch.object(WORKER.AnchoredRoot, 'copy_from', side_effect=OSError('fixture copy failure')):
                with self.assertRaises(OSError):
                    WORKER.transfer({'runId': 'a' * 12, 'directoryApi': 'anchored'})
            self.assertEqual(b'abc', source.read_bytes())

    @unittest.skipIf(os.name == 'nt', 'Directory allocation checks require the bounded Linux fixture')
    def test_parent_allocation_is_checked_before_copying_or_removing_a_seed_file(self):
        with tempfile.TemporaryDirectory() as directory:
            parent = Path(directory).resolve()
            native = {role: parent / ('native-' + role) for role in ('data', 'config')}
            destination = {role: parent / ('destination-' + role) for role in ('data', 'config')}
            for root in [*native.values(), *destination.values()]:
                root.mkdir()
                (root / WORKER.MARKER).write_text('a' * 12)
            (native['data'] / 'nested').mkdir()
            source = native['data'] / 'nested/file'
            source.write_bytes(b'abc')
            manifest = WORKER.inventory(native, 'a' * 12, normalize=True)
            manifest['inputSha256'] = WORKER.input_digest(manifest)
            Path('/work/seed-manifest.json').write_text(json.dumps(manifest))
            original = WORKER.AnchoredRoot.mkdir
            def oversized_parent(anchored, relative, include_parent=False):
                info, parent_info = original(anchored, relative, include_parent=True)
                if parent_info is not None:
                    parent_info = SimpleNamespace(st_blocks=1000000)
                return info, parent_info
            with mock.patch.object(WORKER, 'NATIVE', native), mock.patch.object(WORKER, 'DESTINATION', destination), \
                    mock.patch.object(WORKER.AnchoredRoot, 'mkdir', new=oversized_parent):
                with self.assertRaises(ValueError):
                    WORKER.transfer({'runId': 'a' * 12, 'directoryApi': 'anchored'})
            self.assertEqual(b'abc', source.read_bytes())

    def test_only_the_pinned_bounded_fixture_can_be_controlled(self):
        facts = self.facts()
        original = PROFILE.EXISTING.owned
        try:
            PROFILE.EXISTING.owned = lambda identifier, run_id: facts
            PROFILE.owned('a' * 64, 'c' * 12, 'sha256:' + 'b' * 64)
            for field, value in (('Privileged', True), ('NetworkMode', 'host'), ('Memory', 512 * 1024 ** 2), ('MemorySwap', 256 * 1024 ** 2), ('CapDrop', [])):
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
