import contextlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location("transfer_failure_review", Path(__file__).resolve().parents[1] / "maintenance/transfer_failure_review.py")
review = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(review)


class FailureCensusTest(unittest.TestCase):
    def test_original_share_restriction_is_distinct_from_account_and_share_creation(self):
        cases = [
            ("read Quark share directory failed: 分享者账号被封禁，访问受限", "SOURCE_DIRECTORY", "SOURCE_SHARE_BLOCKED"),
            ("quark-auto-save run failed: 分享者被封禁", "TRANSFER", "SOURCE_SHARE_BLOCKED"),
            ("Quark share creation failed: 当前用户被封禁，分享受限", "OWN_SHARE_CREATE", "ACCOUNT_SHARE_BLOCKED"),
            ("read Quark share directory failed: 当前用户被封禁", "SOURCE_DIRECTORY", "POLICY_REJECTED"),
            ("read Quark share directory failed: 需要提取码", "SOURCE_DIRECTORY", "SOURCE_CODE_REQUIRED"),
        ]
        for message, stage, reason in cases:
            with self.subTest(message=message):
                self.assertEqual(review.diagnosis("QUARK", message), (stage, reason))

    def test_baidu_minus21_and_legacy_challenge_do_not_assert_session_loss(self):
        self.assertEqual(review.diagnosis("BAIDU", "BAIDU_API_NEG_21_SOURCE_DIRECTORY"), ("SOURCE_DIRECTORY", "BAIDU_NEG_21"))
        self.assertEqual(review.diagnosis("BAIDU", "CHALLENGE_REQUIRED"), ("LEGACY", "LEGACY_CHALLENGE_UNDETERMINED"))
        self.assertEqual(review.diagnosis("BAIDU", "BAIDU_API_NEG_6_ACCOUNT_TOKEN"), ("PRECHECK", "ACCOUNT_SESSION_INVALID"))

    def test_scan_reasons_take_precedence_over_bare_season_identity(self):
        for suffix, reason in (("EMPTY", "NO_DIRECT_MEDIA"), ("INCOMPLETE", "SCAN_INCOMPLETE"),
                               ("CHANGED", "DIRECTORY_CHANGED"), ("UNSAFE", "UNSAFE_CONTENT"),
                               ("METADATA_UNAVAILABLE", "METADATA_UNAVAILABLE")):
            with self.subTest(suffix=suffix):
                self.assertEqual(review.diagnosis("QUARK", "Quark source has no explicit season 1; scope=" + suffix), ("SOURCE_SCOPE", reason))
        self.assertEqual(review.diagnosis("QUARK", "Quark source year 2015 does not match the target 2009"), ("SOURCE_SCOPE", "YEAR_CONFLICT"))

    def test_saved_content_failures_do_not_become_source_identity_errors(self):
        self.assertEqual(review.diagnosis("QUARK", "Quark share creation failed: saved path is empty"), ("OWN_SHARE_CREATE", "SAVED_PATH_EMPTY"))
        self.assertEqual(review.diagnosis("QUARK", "Quark share creation failed: saved files has no media files"), ("OWN_SHARE_CREATE", "NO_SAVED_MEDIA"))
        self.assertEqual(review.diagnosis("QUARK", "Quark saved files has no media files"), ("SAVED_DIRECTORY_VERIFY", "NO_SAVED_MEDIA"))
        self.assertEqual(review.diagnosis("QUARK", "Quark source directory has no video files"), ("SOURCE_SCOPE", "NO_DIRECT_MEDIA"))
        self.assertEqual(review.diagnosis("QUARK", "Quark selected directory has no verified direct video files"), ("SOURCE_SCOPE", "NO_DIRECT_MEDIA"))
        self.assertEqual(review.diagnosis("QUARK", "Quark share refresh failed: saved files has no media files"), ("OWN_SHARE_VERIFY", "SHARE_REFRESH_FAILED"))

    def test_census_preserves_status_and_repeats_but_never_emits_private_values(self):
        base = {"provider": "QUARK", "movieId": "tmdb_tv_310818", "origin": "QQ_BOT", "createdAt": "2026-12-17 12:00:00",
                "error": "Quark source has no explicit season 1; private Cookie=SECRET https://pan.quark.cn/s/private?pwd=abcd", "sourceHash": "PRIVATE_HASH"}
        rows = [{**base, "id": 1, "status": "FAILED", "hasSavedPath": False},
                {**base, "id": 2, "status": "FAILED", "hasSavedPath": False},
                {**base, "id": 3, "status": "SUBMITTED", "hasShareUrl": True, "origin": "PRIVATE_ACCOUNT_TAG"},
                {**base, "id": 4, "status": "UNKNOWN", "hasSavedPath": True},
                {**base, "id": 5, "status": "ACTION_REQUIRED", "createdAt": "2026-12-18 00:00:00"}]
        report = review.summarize(rows, cutoff=review.parse_time("2026-12-17 12:50:00"), since=review.parse_time("2026-12-11"), focus_movies=("tmdb_tv_310818",))
        all_ = report["providers"]["QUARK"]["all"]
        self.assertEqual(all_["tasks"], 4)
        self.assertEqual(all_["failureTasks"], 2)
        self.assertEqual(all_["statuses"]["SUBMITTED"], 1)
        self.assertEqual(all_["submittedWithShareUrl"], 1)
        self.assertEqual(all_["seasonIdentityNumbers"], {"1": 2})
        self.assertEqual(report["providers"]["QUARK"]["focusMovies"]["tmdb_tv_310818"]["uniqueSourceHashes"], 1)
        self.assertEqual(all_["origins"]["QQ_BOT"]["failureReasons"], {"SEASON_IDENTITY": 2})
        encoded = json.dumps(report)
        for value in ("PRIVATE_HASH", "PRIVATE_ACCOUNT_TAG", "SECRET", "pan.quark.cn", "pwd", "Cookie"):
            self.assertNotIn(value, encoded)

    def test_query_reads_only_minimum_task_fields_with_select_only(self):
        proc = subprocess.CompletedProcess([], 0, b'{"provider":"QUARK","id":1}\n', b'PRIVATE_MYSQL_STDERR')
        with patch.object(Path, "is_file", return_value=True), patch.object(review.subprocess, "run", return_value=proc) as mocked:
            self.assertEqual(review.query_rows(Path(__file__).resolve(), review.parse_time("2026-12-17 12:50:00")), [{"provider": "QUARK", "id": 1}])
        sql = mocked.call_args.kwargs["input"].decode("utf-8")
        self.assertTrue(all(statement.lstrip().startswith("SELECT ") for statement in sql.split(";") if statement.strip()))
        self.assertNotIn("original_url,", sql)
        self.assertNotIn("account_uid", sql)
        self.assertNotIn("response_payload", sql)
        self.assertIn("'$.origin'", sql)

    def test_failure_does_not_echo_server_error_or_raw_rows(self):
        proc = subprocess.CompletedProcess([], 1, b'PRIVATE_RAW_TASK', b'PRIVATE_MYSQL_SECRET')
        with patch.object(Path, "is_file", return_value=True), patch.object(review.subprocess, "run", return_value=proc):
            with self.assertRaisesRegex(RuntimeError, "status 1") as raised:
                review.query_rows(Path(__file__).resolve(), review.parse_time("2026-12-17"))
            self.assertNotIn("PRIVATE", str(raised.exception))
        error = io.StringIO()
        with patch.object(review, "query_rows", side_effect=RuntimeError("PRIVATE_MYSQL_SECRET")), contextlib.redirect_stderr(error):
            self.assertEqual(review.main(["--mysql", "--cutoff", "2026-12-17"]), 2)
        self.assertNotIn("PRIVATE", error.getvalue())



class SeriesScopeClassificationTest(unittest.TestCase):
    def test_unknown_season_series_is_content_identity_not_login(self):
        value = review.diagnosis("QUARK", "Quark source target series directory could not be identified; scope=IDENTITY")
        self.assertEqual(value, review.Diagnosis("SOURCE_SCOPE", "SERIES_IDENTITY"))

    def test_changed_series_inventory_retains_specific_reason(self):
        value = review.diagnosis("QUARK", "Quark source target series directory could not be identified; scope=CHANGED")
        self.assertEqual(value, review.Diagnosis("SOURCE_SCOPE", "DIRECTORY_CHANGED"))

if __name__ == "__main__":
    unittest.main()
