import hashlib
import importlib.util
import json
from pathlib import Path
import unittest


PATH = Path(__file__).resolve().parents[1] / 'maintenance/poster_copy_recovery.py'
SPEC = importlib.util.spec_from_file_location('poster_copy_recovery', PATH)
RECOVERY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RECOVERY)


class PosterRecoveryBoundaryTest(unittest.TestCase):
    def receipt(self):
        return {'complete': True, 'sourceReadOnly': True, 'productionChanged': False, 'runId': '123456789abc',
                'copiedObjects': 1, 'copiedBytes': 5}

    def manifest(self):
        return [{'key': 'mv/fixture/poster.jpg', 'bytes': 5, 'sha256': hashlib.sha256(b'image').hexdigest()}]

    def test_only_complete_explicitly_read_only_original_copy_is_accepted(self):
        RECOVERY.validate_source(self.receipt())
        for changed in ({'complete': False}, {'productionChanged': None}, {'sourceReadOnly': False},
                        {'volumeKind': 'poster-verification-recovery'}, {'runId': 'other'}):
            with self.assertRaises(RuntimeError):
                RECOVERY.validate_source(dict(self.receipt(), **changed))

    def test_zero_negative_and_over_budget_copies_are_rejected(self):
        for changed in ({'copiedBytes': 0}, {'copiedBytes': -1}, {'copiedBytes': 2 * 1024 ** 3 + 1},
                        {'copiedObjects': 30001}, {'copiedObjects': True}):
            with self.assertRaises(RuntimeError):
                RECOVERY.validate_source(dict(self.receipt(), **changed))

    def test_manifest_must_match_count_bytes_and_unique_keys(self):
        data = json.dumps(self.manifest()).encode()
        self.assertEqual(hashlib.sha256(data).hexdigest(), RECOVERY.validate_manifest(data, self.receipt()))
        for rows, receipt in (([], self.receipt()), (self.manifest(), dict(self.receipt(), copiedBytes=4)),
                              (self.manifest() * 2, dict(self.receipt(), copiedObjects=2, copiedBytes=10))):
            with self.assertRaises(RuntimeError):
                RECOVERY.validate_manifest(json.dumps(rows).encode(), receipt)

    def test_recorded_manifest_digest_and_content_digest_cannot_be_ignored(self):
        data = json.dumps(self.manifest()).encode()
        with self.assertRaises(RuntimeError):
            RECOVERY.validate_manifest(data, dict(self.receipt(), objectManifestSha256='0' * 64))
        with self.assertRaises(RuntimeError):
            RECOVERY.validate_manifest(json.dumps([dict(self.manifest()[0], sha256='invalid')]).encode(), self.receipt())


if __name__ == '__main__':
    unittest.main()
