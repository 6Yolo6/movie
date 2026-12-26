import collections
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

from tools.maintenance import storage_inventory as INVENTORY


class StorageInventoryTest(unittest.TestCase):
    def test_sensitive_and_self_inventory_paths_are_rejected_before_metadata_access(self):
        paths = ('E:/releases/research/runtime/data/config.json', 'E:/releases/research/runtime/logs/result.json',
                 'D:/movie/docs/local-career/notes.md', 'E:/releases/accounts/account.json',
                 'E:/releases/private/config.json', 'E:/releases/.ENV.backup.json', 'E:/releases/M1-inventory.json')
        with mock.patch.object(Path, 'lstat', side_effect=AssertionError('Excluded paths must not be queried')):
            for name in paths:
                with self.subTest(path=name):
                    self.assertFalse(INVENTORY.safe_reference(Path(name)))

    def test_only_bounded_regular_reference_files_are_accepted(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            valid = root / 'reference.json'
            valid.write_text('{}', encoding='utf-8')
            self.assertTrue(INVENTORY.safe_reference(valid))
            self.assertFalse(INVENTORY.safe_reference(root / 'missing.json'))
            folder = root / 'folder.json'
            folder.mkdir()
            self.assertFalse(INVENTORY.safe_reference(folder))
            image = root / 'image.bin'
            image.write_bytes(b'abc')
            self.assertFalse(INVENTORY.safe_reference(image))
            inventory = root / 'm1-prior.json'
            inventory.write_text('{}', encoding='utf-8')
            self.assertFalse(INVENTORY.safe_reference(inventory))
            self.assertTrue(INVENTORY.safe_reference(inventory, allow_inventory=True))
            large = root / 'large.json'
            with large.open('wb') as stream:
                stream.truncate(2_000_001)
            self.assertFalse(INVENTORY.safe_reference(large))

    def test_reparse_or_linked_parents_are_rejected_before_querying_the_child(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            parent, target = root / 'linked', root / 'linked/reference.json'
            original = Path.lstat
            def observed(path):
                if path == target:
                    raise AssertionError('The child of a linked directory must not be queried')
                if path == parent:
                    return SimpleNamespace(st_mode=stat.S_IFDIR, st_file_attributes=0x400)
                return original(path)
            with mock.patch.object(Path, 'lstat', new=observed):
                self.assertFalse(INVENTORY.safe_reference(target))

    @unittest.skipIf(os.name == 'nt', 'Actual symbolic links require Windows creation privileges')
    def test_real_links_and_fifo_archives_are_rejected_without_reading_targets(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            original = root / 'original.json'
            original.write_text('{}')
            linked = root / 'linked.json'
            linked.symlink_to(original)
            self.assertFalse(INVENTORY.safe_reference(linked))
            fifo = root / 'fifo.jar'
            os.mkfifo(fifo)
            with self.assertRaises(ValueError):
                INVENTORY.archive_digest(fifo)

    def test_prior_inventory_retains_only_valid_protected_ids_and_never_reads_their_paths(self):
        report = {'images': [{'id': 'sha256:' + 'a' * 64, 'classification': 'protected'},
                             {'id': 'sha256:' + 'b' * 64, 'classification': 'review-candidate'}],
                  'agentArchives': [{'sha256': 'c' * 64, 'classification': 'protected',
                                     'path': 'E:/releases/research/runtime/data/forbidden.jar'}]}
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory).resolve() / 'm1-prior.json'
            path.write_text(json.dumps(report), encoding='utf-8')
            result = INVENTORY.previous_protection(path)
            self.assertEqual({'sha256:' + 'a' * 64}, result['images'])
            self.assertEqual({'c' * 64}, result['archives'])
            self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(), result['sha256'])
            for change in ('missing-images', 'bad-id', 'bad-classification', 'bad-archive'):
                altered = copy.deepcopy(report)
                if change == 'missing-images':
                    altered.pop('images')
                elif change == 'bad-id':
                    altered['images'][0]['id'] = 'not-an-image'
                elif change == 'bad-classification':
                    altered['images'][0]['classification'] = 'delete'
                else:
                    altered['agentArchives'][0]['sha256'] = 'invalid'
                path.write_text(json.dumps(altered), encoding='utf-8')
                with self.subTest(change=change), self.assertRaises(ValueError):
                    INVENTORY.previous_protection(path)
        self.assertEqual(set(), INVENTORY.previous_protection(None)['images'])

    def test_discovery_excludes_data_logs_and_personal_materials_at_both_stages(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            repo, agent, releases = root / 'repo', root / 'agent', root / 'releases'
            for checkout in (repo, agent):
                (checkout / 'docs').mkdir(parents=True)
                (checkout / 'docs/status.md').write_text('reference', encoding='utf-8')
            releases.mkdir()
            valid = releases / 'recovery.json'
            valid.write_text('{}', encoding='utf-8')
            def output(command):
                if command[0] == 'git':
                    return 'docs/status.md\ndocs/local-career/private.md\n'
                self.assertIn('--glob-case-insensitive', command)
                self.assertIn('!data', command)
                self.assertIn('!logs', command)
                return '\n'.join(str(path) for path in (valid, releases / 'runtime/data/private.json',
                                                        releases / 'runtime/logs/result.json'))
            original = Path.lstat
            def guarded(path):
                if any(part in ('data', 'logs', 'local-career') for part in path.parts):
                    raise AssertionError('Excluded discovery paths must not be queried')
                return original(path)
            with mock.patch.object(INVENTORY, 'output', new=output), mock.patch.object(Path, 'lstat', new=guarded):
                paths = INVENTORY.reference_paths(repo, agent, releases)
            self.assertEqual({repo / 'docs/status.md', agent / 'docs/status.md', valid}, set(paths))

    def test_indexed_image_matching_preserves_legacy_prefix_and_tag_rules(self):
        images = {'sha256:' + 'a' * 12 + 'b' * 52: {'tags': ['gying:old', 'python:3']},
                  'sha256:' + 'a' * 12 + 'c' * 52: {'tags': ['gying:old-extra']},
                  'sha256:' + 'd' * 64: {'tags': ['python:3.12', 'x:y']},
                  'sha256:' + 'e' * 64: {'tags': []}}
        references = INVENTORY.ImageReferences(images)
        legacy = re.compile(r'(?<![0-9a-f])[0-9a-f]{8,64}(?![0-9a-f])', re.IGNORECASE)
        cases = ['a' * 12, 'A' * 12 + 'B' * 52, 'a' * 7, 'd' * 65, 'base python:3.12', 'gying:old', 'unrelated',
                 'gying:old-extra' * 100, 'prefix-x:y', 'GYING:OLD', 'd' * 10000 + '|' + 'e' * 64, '']
        cases.extend('sha256:' + identifier[7:7 + width].upper() for identifier in images for width in range(8, 65))
        for text in cases:
            hashes = {value.lower() for value in legacy.findall(text)}
            expected = {identifier for identifier, image in images.items()
                        if any(identifier.split(':', 1)[1].startswith(value) for value in hashes)
                        or any(tag in text for tag in image['tags'])}
            with self.subTest(text=text[:80]):
                self.assertEqual(expected, references.matches(text))

    def test_container_snapshot_uses_bounded_batches_without_environment_values(self):
        identifiers = [f'{number:064x}' for number in range(83)]
        batches = []

        def output(command):
            if command[1] == 'ps':
                return '\n'.join(reversed(identifiers))
            self.assertEqual(['docker', 'inspect', '--type', 'container', '--format'], command[:5])
            self.assertNotIn('.Env', command[5])
            self.assertIn('com.docker.compose.project.config_files', command[5])
            self.assertIn('.State.StartedAt', command[5])
            batch = command[6:]
            batches.append(len(batch))
            return '\n'.join(json.dumps({'id': identifier}) for identifier in reversed(batch))

        with mock.patch.object(INVENTORY, 'output', side_effect=output):
            self.assertEqual(identifiers, [row['id'] for row in INVENTORY.container_snapshot()])
        self.assertEqual([40, 40, 3], batches)

    def test_container_snapshot_rejects_missing_duplicate_and_unrequested_rows(self):
        identifiers = ['a' * 64, 'b' * 64]
        for rows in (identifiers[:1], [identifiers[0]] * 2, [identifiers[0], 'c' * 64]):
            records = '\n'.join(json.dumps({'id': identifier}) for identifier in rows)
            with self.subTest(rows=rows), mock.patch.object(INVENTORY, 'output', side_effect=['\n'.join(identifiers), records]):
                with self.assertRaises(RuntimeError):
                    INVENTORY.container_snapshot()

    def test_archive_hash_uses_bounded_reads_and_keeps_original_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory).resolve() / 'archive.jar'
            payload = b'fixture\r\n\0' * 250000
            path.write_bytes(payload)
            before = path.stat()
            with mock.patch.object(Path, 'read_bytes', side_effect=AssertionError('Do not materialize the whole archive')):
                self.assertEqual(hashlib.sha256(payload).hexdigest(), INVENTORY.archive_digest(path))
            self.assertEqual(before.st_mtime_ns, path.stat().st_mtime_ns)

    def fixture(self, root):
        repo, agent, releases = root / 'repo', root / 'agent', root / 'releases'
        for path in (repo / 'docs', agent / '.local/runtime/backend', agent / '.local/control', releases):
            path.mkdir(parents=True)
        document, receipt = repo / 'docs/status.md', releases / 'recovery.json'
        document.write_text('reference document', encoding='utf-8')
        receipt.write_text(json.dumps({'image': 'sha256:' + 'e' * 64}), encoding='utf-8')
        record = {'processId': 42, 'startedAt': 'fixture-start', 'instanceId': 'fixture-instance',
                  'controlDirectory': str(agent / '.local/control')}
        (agent / '.local/backend.pid.json').write_text(json.dumps(record), encoding='utf-8')
        (agent / '.local/control/identity.json').write_text(json.dumps(record), encoding='utf-8')
        digest = hashlib.sha256(b'fixture archive').hexdigest()
        archive = agent / '.local/runtime/backend' / digest / 'local-ai-agent.jar'
        archive.parent.mkdir()
        archive.write_bytes(b'fixture archive')
        prior = releases / 'm1-prior.json'
        prior.write_text(json.dumps({'images': [{'id': 'sha256:' + 'c' * 64, 'classification': 'protected'}],
                                    'agentArchives': [{'sha256': digest, 'path': str(archive), 'classification': 'protected'}]}), encoding='utf-8')
        images = [{'Id': 'sha256:' + name * 64, 'RepoTags': [], 'Created': 'fixture-created', 'Size': 1000,
                   'RootFS': {'Layers': ['sha256:' + 'f' * 64]}, 'Config': {'Env': ['FIXTURE_SECRET=fixture-not-exported']}}
                  for name in 'abcde']
        images[1]['RepoTags'] = ['gying:rollback-fixture']
        container = {'id': '2' * 64, 'name': '/fixture-backend', 'image': images[0]['Id'], 'state': 'running',
                     'startedAt': 'fixture-start', 'configFiles': str(receipt)}
        def output(command):
            if command == ['git', 'rev-parse', '--show-toplevel']:
                return str(repo)
            if command == ['git', 'rev-parse', 'HEAD']:
                return '1' * 40
            if command == ['docker', 'image', 'ls', '-aq', '--no-trunc']:
                return '\n'.join(image['Id'] for image in images)
            if command[:3] == ['docker', 'image', 'inspect']:
                return json.dumps(images)
            if command == ['docker', 'ps', '-aq', '--no-trunc']:
                return '2' * 64
            if command[:2] == ['docker', 'inspect']:
                return json.dumps(container)
            if command == ['docker', 'image', 'ls', '--format', 'json']:
                return '\n'.join(json.dumps({'ID': image['Id'][7:19], 'Size': '1kB'}) for image in images)
            raise AssertionError('Unexpected command: ' + command[0])
        usage = {'available': True, 'imageLayerBytes': 5000,
                 'images': [{'Id': image['Id'], 'Size': 1000, 'SharedSize': 500, 'Containers': 0} for image in images]}
        args = SimpleNamespace(agent_root=agent, release_root=releases, previous_inventory=prior,
                               output=releases / 'm1-result.json', vhdx=None)
        return args, repo, document, receipt, images, output, usage

    def collect_fixture(self, root, unknown_size=False, churn=None, missing_identity=False, changed_archive=False):
        args, repo, document, receipt, images, output, usage = self.fixture(root)
        if changed_archive:
            previous = json.loads(args.previous_inventory.read_text(encoding='utf-8'))
            previous['agentArchives'][0]['sha256'] = 'f' * 64
            args.previous_inventory.write_text(json.dumps(previous), encoding='utf-8')
        record_path = args.agent_root / '.local/backend.pid.json'
        if missing_identity:
            for path in (record_path, args.agent_root / '.local/control/identity.json'):
                value = json.loads(path.read_text(encoding='utf-8'))
                value.pop('processId')
                path.write_text(json.dumps(value), encoding='utf-8')
        if unknown_size:
            usage['images'] = [image for image in usage['images'] if image['Id'] != 'sha256:' + 'd' * 64]
        counts = collections.Counter()
        command_counts = collections.Counter()
        def observed_output(command):
            command_counts[tuple(command)] += 1
            result = output(command)
            if (churn == 'images' and command == ['docker', 'image', 'ls', '-aq', '--no-trunc']
                    and command_counts[tuple(command)] > 1):
                return result + '\nsha256:' + 'f' * 64
            if (churn == 'containers' and command == ['docker', 'ps', '-aq', '--no-trunc']
                    and command_counts[tuple(command)] > 1):
                return result + '\n' + '3' * 64
            if churn == 'tags' and command[:3] == ['docker', 'image', 'inspect'] and command_counts[tuple(command)] > 1:
                altered = json.loads(result)
                altered[3]['RepoTags'] = ['gying:new-required-tag']
                return json.dumps(altered)
            if churn in ('startedAt', 'name', 'image', 'state', 'configFiles') and command[:2] == ['docker', 'inspect'] \
                    and command_counts[tuple(command)] > 1:
                return json.dumps({**json.loads(result), churn: 'changed'})
            return result
        original_read = Path.read_text
        def read(path, *arguments, **keywords):
            counts[path] += 1
            result = original_read(path, *arguments, **keywords)
            if churn == 'agent' and path == record_path and counts[path] > 1:
                value = json.loads(result)
                value['instanceId'] = 'other-instance'
                return json.dumps(value)
            return result
        with mock.patch.object(INVENTORY, 'output', new=observed_output), \
                mock.patch.object(INVENTORY, 'reference_paths', return_value=[document]), \
                mock.patch.object(INVENTORY, 'run', return_value=subprocess.CompletedProcess([], 1, '', 'fixture-missing-snapshot')), \
                mock.patch.object(INVENTORY, 'image_usage', return_value=usage), \
                mock.patch.object(INVENTORY, 'build_cache_partitions', return_value={'partitions': [], 'netReclaimableBytes': None}), \
                mock.patch.object(Path, 'read_text', new=read):
            result = INVENTORY.collect(args)
        self.assertFalse(args.output.exists())
        self.assertEqual(1, counts[document])
        self.assertEqual(1, counts[receipt])
        self.assertNotIn('fixture-not-exported', json.dumps(result))
        self.assertIsNone(result['netReclaimableBytes'])
        self.assertEqual({'sha256:' + 'd' * 64}, {image['id'] for image in result['images']
                                               if image['classification'] == 'review-candidate'})
        self.assertEqual('protected', result['agentArchives'][0]['classification'])
        return result

    def test_collection_streams_references_once_and_preserves_all_prior_protections(self):
        with tempfile.TemporaryDirectory() as directory:
            result = self.collect_fixture(Path(directory).resolve())
        self.assertEqual(4, result['summary']['protectedImages'])
        self.assertEqual(500, result['summary']['candidateUniqueImageBytesEngineView'])
        self.assertTrue(result['summary']['candidateImageUsageComplete'])

    def test_missing_engine_accounting_is_unknown_not_zero(self):
        with tempfile.TemporaryDirectory() as directory:
            result = self.collect_fixture(Path(directory).resolve(), unknown_size=True)
        self.assertIsNone(result['summary']['candidateUniqueImageBytesEngineView'])
        self.assertFalse(result['summary']['candidateImageUsageComplete'])

    def test_changed_docker_or_agent_snapshot_cannot_produce_a_candidate_list(self):
        for churn in ('images', 'containers', 'agent', 'tags', 'startedAt', 'name', 'image', 'state', 'configFiles'):
            with self.subTest(churn=churn), tempfile.TemporaryDirectory() as directory, self.assertRaises(RuntimeError):
                self.collect_fixture(Path(directory).resolve(), churn=churn)

    def test_two_missing_identity_fields_do_not_count_as_a_match(self):
        with tempfile.TemporaryDirectory() as directory:
            result = self.collect_fixture(Path(directory).resolve(), missing_identity=True)
        self.assertFalse(result['agentReadyIdentityMatches'])

    def test_previously_protected_archive_path_cannot_be_demoted_after_digest_change(self):
        with tempfile.TemporaryDirectory() as directory:
            result = self.collect_fixture(Path(directory).resolve(), changed_archive=True)
        self.assertEqual('protected', result['agentArchives'][0]['classification'])
        self.assertTrue(result['agentArchives'][0]['previousProtectedDigestChanged'])


if __name__ == '__main__':
    unittest.main()
