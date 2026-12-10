import importlib.util
from pathlib import Path
import sys
import unittest


MAINTENANCE = Path(__file__).resolve().parents[1] / 'maintenance'
sys.path.insert(0, str(MAINTENANCE))
SPEC = importlib.util.spec_from_file_location('service_activity_candidate', MAINTENANCE / 'service_activity_candidate.py')
CANDIDATE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CANDIDATE)


class ActivitySourceOverlayTest(unittest.TestCase):
    def test_candidate_tag_binds_all_overlay_files_and_the_base_image(self):
        files = {'social-publisher/index.mjs': 'first', 'social-publisher/service-activity.mjs': 'second'}
        tag = CANDIDATE.overlay_tag('publisher', 'base', files)
        self.assertEqual(tag, CANDIDATE.overlay_tag('publisher', 'base', dict(reversed(list(files.items())))))
        self.assertNotEqual(tag, CANDIDATE.overlay_tag('publisher', 'other-base', files))
        for name in files:
            changed = dict(files)
            changed[name] = 'changed'
            self.assertNotEqual(tag, CANDIDATE.overlay_tag('publisher', 'base', changed))

    def source(self, value):
        return ('from urllib.parse import parse_qs, urlparse, urljoin, unquote\n'
                'def other_business():\n    return "unchanged"\n'
                f'class BoundedThreadingHTTPServer:\n    marker = {value!r}\n'
                f'def serve_source(server):\n    return {value!r}\n'
                f'class GyingSourceApiHandler:\n    marker = {value!r}\n')

    def test_only_allowed_units_and_import_are_replaced(self):
        baseline = self.source('old')
        current = self.source('new') + 'def unrelated_experiment():\n    return "never copied"\n'
        result = CANDIDATE.source_overlay(baseline, baseline, current)
        self.assertIn('marker = \'new\'', result)
        self.assertIn('def other_business():\n    return "unchanged"', result)
        self.assertIn('from .service_activity import ActivityMonitor', result)
        self.assertNotIn('unrelated_experiment', result)

    def test_changed_live_baseline_or_storage_candidate_is_rejected(self):
        baseline = self.source('old')
        with self.assertRaises(ValueError):
            CANDIDATE.source_overlay(baseline + '\n', baseline, self.source('new'))
        with self.assertRaises(ValueError):
            CANDIDATE.source_overlay(baseline, baseline, self.source('POSTER_WRITE_MODE'))


if __name__ == '__main__':
    unittest.main()
