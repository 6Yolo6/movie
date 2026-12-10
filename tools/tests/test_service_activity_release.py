import copy
import importlib.util
from pathlib import Path
import sys
import unittest


MAINTENANCE = Path(__file__).resolve().parents[1] / 'maintenance'
sys.path.insert(0, str(MAINTENANCE))
SPEC = importlib.util.spec_from_file_location('service_activity_release', MAINTENANCE / 'service_activity_release.py')
RELEASE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RELEASE)


class ActivityReleaseGateTest(unittest.TestCase):
    def test_source_pass_cannot_be_replaced_by_global_or_publisher_pass(self):
        candidate = {'images': {'source': 'fixture-image'}}
        protocol = {'candidateImages': candidate['images']}
        checks = [{name: True for name in ('digestEqual', 'cpuPassed', 'p95Passed', 'rssPassed', 'peakPassed')} for index in range(4)]
        screen = {'completed': True, 'productionChanged': False, 'pairs': [
            {'pair': index, 'role': 'source', 'passed': True, 'checks': copy.deepcopy(checks)} for index in range(1, 4)]}
        RELEASE.validate_screen(candidate, screen, protocol)
        for key, value in [('cpuPassed', False), ('p95Passed', False), ('digestEqual', False)]:
            changed = copy.deepcopy(screen)
            changed['pairs'][1]['checks'][0][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                RELEASE.validate_screen(candidate, changed, protocol)
        changed = copy.deepcopy(screen)
        changed['pairs'][0]['role'] = 'publisher'
        with self.assertRaises(ValueError):
            RELEASE.validate_screen(candidate, changed, protocol)


if __name__ == '__main__':
    unittest.main()
