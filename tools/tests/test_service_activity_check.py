import copy
import importlib.util
from pathlib import Path
import tempfile
import unittest


SPEC = importlib.util.spec_from_file_location('service_activity_check',
        Path(__file__).resolve().parents[1] / 'maintenance/service_activity_check.py')
CHECK = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CHECK)


def fixture(stage):
    return {'Id': 'a' * 64, 'Config': {'Labels': {CHECK.LABEL: CHECK.KIND, CHECK.RUN_LABEL: 'b' * 12}},
            'HostConfig': {'NetworkMode': 'none', 'PortBindings': {}, 'Privileged': False,
                           'ReadonlyRootfs': True, 'Memory': 256 * 1024 ** 2, 'NanoCpus': 10 ** 9},
            'Mounts': [{'Type': 'bind', 'Source': str(stage.resolve()), 'Destination': '/fixture-source', 'RW': False}]}


class ActivityFixtureTest(unittest.TestCase):
    def test_single_service_staging_requires_only_its_own_entrypoint(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            publisher = root / 'social-publisher'
            publisher.mkdir()
            (publisher / 'index.mjs').write_text('export {};', encoding='utf-8')
            CHECK.validate_source_root(root, ['publisher'])
            for roles in (['source'], ['source', 'publisher'], [], ['publisher', 'publisher'], ['unknown']):
                with self.subTest(roles=roles), self.assertRaises(ValueError):
                    CHECK.validate_source_root(root, roles)

    def test_only_exact_readonly_owned_source_fixture_can_be_controlled(self):
        stage = Path('tmp/activity-safety-test')
        facts = fixture(stage)
        self.assertEqual(facts, CHECK.validate_fixture(facts, 'a' * 64, 'b' * 12, stage))
        for key, value in [('NetworkMode', 'gying-net'), ('PortBindings', {'8091/tcp': [{}]}),
                           ('Privileged', True), ('ReadonlyRootfs', False), ('Memory', 0), ('NanoCpus', 0)]:
            changed = copy.deepcopy(facts)
            changed['HostConfig'][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                CHECK.validate_fixture(changed, 'a' * 64, 'b' * 12, stage)
        for key, value in [('RW', True), ('Source', str(Path('elsewhere').resolve())),
                           ('Destination', '/app'), ('Type', 'volume')]:
            changed = copy.deepcopy(facts)
            changed['Mounts'][0][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                CHECK.validate_fixture(changed, 'a' * 64, 'b' * 12, stage)

    def test_wrong_ownership_and_short_ids_are_rejected(self):
        stage = Path('tmp/activity-safety-test')
        facts = fixture(stage)
        for identifier, run_id in [('a' * 12, 'b' * 12), ('c' * 64, 'b' * 12), ('a' * 64, 'c' * 12)]:
            with self.subTest(identifier=identifier), self.assertRaises(ValueError):
                CHECK.validate_fixture(facts, identifier, run_id, stage)

    def test_staging_does_not_copy_credentials_state_or_node_modules(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / 'repo'
            source = root / 'crawler'
            publisher = root / 'social-publisher'
            source.mkdir(parents=True)
            publisher.mkdir()
            (source / 'service_activity.py').write_text('pass', encoding='utf-8')
            (source / '.env').write_text('fixture', encoding='utf-8')
            (publisher / 'index.mjs').write_text('export {};', encoding='utf-8')
            (publisher / 'session.json').write_text('{}', encoding='utf-8')
            (publisher / 'node_modules').mkdir()
            (publisher / 'node_modules' / 'nested.mjs').write_text('fixture', encoding='utf-8')
            manifest = CHECK.stage_sources(root, Path(directory) / 'stage')
            self.assertEqual(['crawler/service_activity.py', 'social-publisher/index.mjs'], sorted(manifest))


if __name__ == '__main__':
    unittest.main()
