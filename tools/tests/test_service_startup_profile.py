"""Startup screening may control only its own disposable, network-none fixture."""
import copy
import importlib.util
from pathlib import Path
import unittest


SPEC = importlib.util.spec_from_file_location('service_startup_profile',
        Path(__file__).resolve().parents[1] / 'maintenance/service_startup_profile.py')
STARTUP = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(STARTUP)


def fixture():
    return {'Id': 'a' * 64, 'Config': {'Labels': {STARTUP.LABEL: STARTUP.KIND, STARTUP.RUN_LABEL: 'b' * 12}},
            'HostConfig': {'NetworkMode': 'none', 'PortBindings': {}, 'Privileged': False,
                           'ReadonlyRootfs': True, 'Memory': 256 * 1024 ** 2, 'NanoCpus': 10 ** 9}, 'Mounts': []}


class StartupIsolationTest(unittest.TestCase):
    def test_exact_fixture_identity_is_required(self):
        self.assertEqual(fixture(), STARTUP.validate_fixture(fixture(), 'a' * 64, 'b' * 12))
        for identifier, run_id in [('a' * 12, 'b' * 12), ('c' * 64, 'b' * 12), ('a' * 64, 'c' * 12)]:
            with self.subTest(identifier=identifier, run_id=run_id):
                with self.assertRaises(ValueError):
                    STARTUP.validate_fixture(fixture(), identifier, run_id)

    def test_production_network_ports_privilege_or_persistence_are_rejected(self):
        for key, value in [('NetworkMode', 'gying-movie_default'), ('PortBindings', {'8091/tcp': [{}]}),
                           ('Privileged', True), ('ReadonlyRootfs', False), ('Memory', 0), ('NanoCpus', 0)]:
            changed = copy.deepcopy(fixture())
            changed['HostConfig'][key] = value
            with self.subTest(key=key):
                with self.assertRaises(ValueError):
                    STARTUP.validate_fixture(changed, 'a' * 64, 'b' * 12)
        changed = fixture()
        changed['Mounts'] = [{'Type': 'bind', 'Destination': '/data'}]
        with self.assertRaises(ValueError):
            STARTUP.validate_fixture(changed, 'a' * 64, 'b' * 12)

    def test_wrong_ownership_labels_cannot_be_cleaned_up(self):
        for labels in ({}, {STARTUP.LABEL: 'production', STARTUP.RUN_LABEL: 'b' * 12}):
            changed = fixture()
            changed['Config']['Labels'] = labels
            with self.assertRaises(ValueError):
                STARTUP.validate_fixture(changed, 'a' * 64, 'b' * 12)


if __name__ == '__main__':
    unittest.main()
