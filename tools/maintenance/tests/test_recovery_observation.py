"""Simulate late startup failures without touching services, SQL or Windows tasks."""
import copy
import contextlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).parents[1] / file)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


w = load("observation_weekly", "weekly_restart.py")
policy = load("service_policy", "windows_service_recovery.py")
GOOD = {"mysqlState": "Running", "failures": []}
STOPPED = {"mysqlState": "Stopped", "failures": ["mysql"]}


class Observation(unittest.TestCase):
    def setUp(self):
        self.context = contextlib.ExitStack()
        self.addCleanup(self.context.close)
        temp = self.context.enter_context(tempfile.TemporaryDirectory())
        self.path = Path(temp) / "attempt" / "state.json"
        self.path.parent.mkdir()
        self.cfg = {"stateRoot": temp, "healthUrls": [], "mysqlService": "MySQL"}
        self.state = {"phase": "recovered", "baseline": {"boot": "previous", "containers": {}},
                      "recoveryBoot": "current", "recoveredAt": w.now()}
        w.save(self.path, self.state)
        self.elapsed = 0
        self.context.enter_context(patch.object(w, "lock", side_effect=lambda c: contextlib.nullcontext()))
        self.context.enter_context(patch.object(w, "boot", return_value="current"))
        self.context.enter_context(patch.object(w.time, "monotonic", side_effect=lambda: self.elapsed))
        self.context.enter_context(patch.object(w.time, "sleep", side_effect=self.advance))

    def advance(self, seconds):
        self.elapsed += seconds

    def test_completion_requires_a_continuous_observation_window(self):
        with patch.object(w, "recovery_sample", return_value=GOOD):
            w.observe_recovery(self.cfg, self.path, seconds=40, interval=20)
        result = w.read(self.path)["verification"]
        self.assertEqual(result["phase"], "stable")
        self.assertEqual(result["samples"], 3)
        self.assertEqual(result["repairs"], 0)
        self.assertEqual(result["continuousSeconds"], 40)

    def test_late_mysql_crash_restarts_observation_after_bounded_recovery(self):
        def repair(c, path):
            data = w.read(path)
            self.assertEqual(data["phase"], "recovery_failed")
            data["phase"] = "recovered"
            w.save(path, data)
            return True
        with patch.object(w, "recovery_sample", side_effect=[GOOD, GOOD, STOPPED, STOPPED, GOOD, GOOD, GOOD]), \
             patch.object(w, "attempt_recovery", side_effect=repair) as restart:
            w.observe_recovery(self.cfg, self.path, seconds=40, interval=20)
        restart.assert_called_once_with(self.cfg, self.path)
        data = w.read(self.path)
        self.assertEqual(data["verification"]["repairs"], 1)
        self.assertEqual(data["verification"]["phase"], "stable")
        self.assertGreaterEqual(self.elapsed, 100)

    def test_sql_failure_never_force_restarts_a_running_database(self):
        with patch.object(w, "recovery_sample", return_value={"mysqlState": "Running", "failures": ["mysql"]}), \
             patch.object(w, "attempt_recovery") as restart, self.assertRaises(w.Blocked):
            w.observe_recovery(self.cfg, self.path, seconds=40, interval=20)
        restart.assert_not_called()
        self.assertEqual(w.read(self.path)["phase"], "recovery_failed")

    def test_repair_budget_survives_task_restarts(self):
        self.state["verification"] = {"boot": "current", "samples": 20, "repairs": 2, "phase": "observing"}
        w.save(self.path, self.state)
        with patch.object(w, "recovery_sample", return_value=STOPPED), \
             patch.object(w, "attempt_recovery") as restart, self.assertRaises(w.Blocked):
            w.observe_recovery(self.cfg, self.path, seconds=40, interval=20)
        restart.assert_not_called()
        with patch.object(w, "attempt_recovery") as restart, self.assertRaises(w.Blocked):
            w.recover_and_verify(self.cfg)
        restart.assert_not_called()

    def test_new_maintenance_prevents_an_old_observer_from_starting_services(self):
        with patch.object(w, "pending", return_value=[self.path.parent / "newer" / "state.json"]), \
             patch.object(w, "recovery_sample") as sample, patch.object(w, "attempt_recovery") as restart:
            w.observe_recovery(self.cfg, self.path, seconds=40, interval=20)
        sample.assert_not_called()
        restart.assert_not_called()

    def test_completed_observation_and_previous_boot_are_not_replayed(self):
        self.state["verification"] = {"boot": "current", "phase": "stable"}
        w.save(self.path, self.state)
        with patch.object(w, "recovery_sample") as sample:
            w.observe_recovery(self.cfg, self.path)
        sample.assert_not_called()
        self.state["recoveryBoot"] = "previous"
        w.save(self.path, self.state)
        with patch.object(w, "observe_recovery") as observe:
            w.recover_and_verify(self.cfg)
        observe.assert_not_called()

    def test_cancelled_fixture_sorting_after_real_journal_does_not_hide_it(self):
        other = self.path.parent.parent / "z-fixture" / "state.json"
        other.parent.mkdir()
        w.save(other, {"phase": "cancelled"})
        with patch.object(w, "observe_recovery") as observe:
            w.recover_and_verify(self.cfg)
        observe.assert_called_once_with(self.cfg, self.path)

    def test_policy_failure_does_not_prevent_service_restoration(self):
        self.cfg["mysqlCrashRecovery"] = True
        self.state["phase"] = "recovery_failed"
        w.save(self.path, self.state)
        def custom_policy(backup):
            raise RuntimeError("policy requires review")
        with patch.object(w, "attempt_recovery", return_value=True) as recover, \
             patch.object(w, "observe_recovery") as observe, \
             patch("runpy.run_path", return_value={"ensure_policy": custom_policy}), \
             self.assertRaisesRegex(w.Blocked, "Service restoration completed"):
            w.recover_and_verify(self.cfg)
        recover.assert_called_once_with(self.cfg, self.path)
        observe.assert_called_once_with(self.cfg, self.path)

    def test_one_transient_http_failure_does_not_restart_the_database(self):
        glitch = {"mysqlState": "Running", "failures": ["https://example.test/"]}
        with patch.object(w, "recovery_sample", side_effect=[glitch, GOOD, GOOD, GOOD]), \
             patch.object(w, "attempt_recovery") as restart:
            w.observe_recovery(self.cfg, self.path, seconds=40, interval=20)
        restart.assert_not_called()
        self.assertEqual(w.read(self.path)["verification"]["phase"], "stable")

    def test_container_identity_drift_is_an_observation_failure(self):
        self.state["baseline"]["containers"][w.BACKEND] = {"id": "original", "image": "same", "running": True}
        other = {"id": "replacement", "image": "same", "running": True, "paused": False,
                 "restarting": False, "health": None}
        with patch.object(w, "mysql_status", return_value="Running"), patch.object(w, "probe_database"), \
             patch.object(w, "containers", return_value={w.BACKEND: other}), patch.object(w, "healthy", return_value=True):
            self.assertIn(w.BACKEND, w.recovery_sample(self.cfg, self.state)["failures"])


class CrashPolicy(unittest.TestCase):
    def setUp(self):
        self.context = contextlib.ExitStack()
        self.addCleanup(self.context.close)
        temp = self.context.enter_context(tempfile.TemporaryDirectory())
        self.backup = Path(temp) / "original.json"
        self.original = {"resetSeconds": 0, "rebootMessage": None, "command": None, "actions": []}

    def test_policy_is_backed_up_before_apply_and_exactly_verified(self):
        def write(value):
            self.assertEqual(json.loads(self.backup.read_text("utf-8")), self.original)
            self.assertEqual(value, policy.POLICY)
        with patch.object(policy, "read_policy", side_effect=[self.original, policy.POLICY]), \
             patch.object(policy, "write_policy", side_effect=write):
            policy.ensure_policy(self.backup)

    def test_repeated_apply_is_a_noop(self):
        with patch.object(policy, "read_policy", return_value=policy.POLICY), \
             patch.object(policy, "write_policy") as write:
            policy.ensure_policy(self.backup)
        write.assert_not_called()
        self.assertFalse(self.backup.exists())

    def test_custom_policy_and_later_edits_are_preserved(self):
        custom = copy.deepcopy(policy.POLICY)
        custom["resetSeconds"] = 60
        with patch.object(policy, "read_policy", return_value=custom), \
             patch.object(policy, "write_policy") as write:
            with self.assertRaises(RuntimeError):
                policy.ensure_policy(self.backup)
            with self.assertRaises(RuntimeError):
                policy.restore_policy(self.backup)
        write.assert_not_called()

    def test_failed_install_keeps_original_for_retry_and_rollback(self):
        with patch.object(policy, "read_policy", return_value=self.original), \
             patch.object(policy, "write_policy", side_effect=OSError("denied")), self.assertRaises(OSError):
            policy.ensure_policy(self.backup)
        self.assertEqual(json.loads(self.backup.read_text("utf-8")), self.original)
        with patch.object(policy, "read_policy", return_value=policy.POLICY), \
             patch.object(policy, "write_policy") as write:
            policy.restore_policy(self.backup)
        write.assert_called_once_with(self.original)


if __name__ == "__main__":
    unittest.main()
