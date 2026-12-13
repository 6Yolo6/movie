"""Safety-focused orchestration tests: no production signals or Windows reboot."""
import contextlib
import copy
import datetime as dt
import importlib.util
import json
import pathlib
import tempfile
import unittest
from unittest.mock import patch, Mock

SPEC = importlib.util.spec_from_file_location("weekly", pathlib.Path(__file__).parents[1] / "weekly_restart.py")
w = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(w)


class MaintenanceSafety(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = pathlib.Path(self.temp.name) / "attempt" / "state.json"
        self.path.parent.mkdir()
        self.cfg = {"stateRoot": self.temp.name, "tasks": sorted(w.TASK_NAMES), "ignoredStaleRows": w.STALE_ROWS,
                    "firstRun": "2026-10-25T09:30:00+08:00", "recoveryExcluded": {},
                    "mysqlService": "MySQL", "docker": "docker", "healthUrls": [], "python": "python"}
        self.original = {"id": "a" * 64, "image": "sha256:original", "running": True, "health": "healthy",
                         "exitCode": 0}
        self.state = {"phase": "stopping", "config": "fixture.json", "stopped": [],
                      "baseline": {"boot": "old-boot", "containers": {"gying-movie-backend-1": self.original},
                                   "tasks": [], "localServices": [], "nativeServices": []}}

    def store(self):
        w.save(self.path, self.state)

    def pending(self):
        self.state["pendingStop"] = {"name": "gying-movie-backend-1", "requestId": "request-a", "receipt": "receipt.json"}
        self.store()

    def receipt(self, **overrides):
        data = {"phase": "completed", "requestId": "request-a", "containerId": self.original["id"], "boot": "old-boot"}
        data.update(overrides)
        w.save(self.path.parent / "receipt.json", data)

    def test_first_future_sunday_only(self):
        for date, allowed in [("2026-10-18T09:30:00+08:00", False), ("2026-10-25T09:29:59+08:00", False),
                              ("2026-10-25T09:30:00+08:00", True), ("2026-10-25T09:40:00+08:00", False),
                              ("2026-10-26T09:30:00+08:00", False)]:
            self.assertEqual(w.within_window(dt.datetime.fromisoformat(date)), allowed)

    def test_final_window_has_bounded_cutoff(self):
        self.assertTrue(w.within_window(dt.datetime.fromisoformat("2026-10-25T10:29:59+08:00"), True))
        self.assertFalse(w.within_window(dt.datetime.fromisoformat("2026-10-25T10:30:00+08:00"), True))

    def test_exact_stale_exception_cannot_hide_updated_work(self):
        old = dict(w.STALE_ROWS[0])
        new = dict(old, updated_at="2026-10-25 09:30:00")
        other = dict(old, id="3427")
        self.assertEqual(w.active([old, new, other], w.STALE_ROWS), [new, other])

    def test_baidu_inflight_query_blocks_work_even_with_an_ignored_legacy_id(self):
        self.cfg.update(mysql="mysql.exe",mysqlDefaults="readonly.cnf")
        def database_query(args, *unused, **kwargs):
            query = args[-1]
            if "FROM baidu_transfer_task WHERE status IN ('RUNNING'" in query:
                return "baidu_transfer_task\t3426\tRUNNING\t2026-09-28 19:56:43"
            return ""
        with patch.object(w, "cmd", side_effect=database_query):
            with self.assertRaises(w.BusyJobs):
                w.assert_idle(self.cfg)

    def test_config_cannot_expand_stale_allowlist(self):
        self.cfg["ignoredStaleRows"] = [*w.STALE_ROWS, dict(w.STALE_ROWS[0], id="other")]
        with self.assertRaises(w.Blocked):
            w.validate_config(self.cfg)

    def test_busy_lock_startup_failure_is_logged_before_preflight(self):
        with patch.object(w, "maintenance_window"), \
             patch.object(w, "lock", side_effect=w.Blocked("Another maintenance/recovery process owns the lock")), \
             patch.object(w.time, "monotonic", side_effect=[0, 31]), patch.object(w, "run") as run:
            with self.assertRaises(w.Blocked):
                w.run_locked(self.cfg, "fixture.json", True)
        run.assert_not_called()
        records = list((pathlib.Path(self.cfg["stateRoot"]) / "attempt-log").glob("*.json"))
        record = w.read(records[0])
        self.assertEqual(record["stage"], "lock")
        self.assertEqual(record["status"], "failed")
        self.assertEqual(w.pending(self.cfg), [])

    def test_short_busy_lock_can_clear_before_execution(self):
        busy = w.Blocked("Another maintenance/recovery process owns the lock")
        with patch.object(w, "maintenance_window"), \
             patch.object(w, "lock", side_effect=[busy, contextlib.nullcontext()]), \
             patch.object(w.time, "monotonic", return_value=0), patch.object(w.time, "sleep") as sleep, \
             patch.object(w, "run") as run:
            w.run_locked(self.cfg, "fixture.json", True)
        sleep.assert_called_once_with(1)
        run.assert_called_once()
        self.assertIn("attempt", run.call_args.kwargs)

    def test_busy_lock_wait_rechecks_the_original_window(self):
        with patch.object(w, "maintenance_window", side_effect=[None, w.Blocked("Outside window")]), \
             patch.object(w, "lock", side_effect=w.Blocked("Another maintenance/recovery process owns the lock")), \
             patch.object(w.time, "monotonic", return_value=0), patch.object(w.time, "sleep"), \
             patch.object(w, "run") as run:
            with self.assertRaisesRegex(w.Blocked, "Outside window"):
                w.run_locked(self.cfg, "fixture.json", True)
        run.assert_not_called()
        record = w.read(next((pathlib.Path(self.cfg["stateRoot"]) / "attempt-log").glob("*.json")))
        self.assertEqual(record["stage"], "waiting_lock")
        self.assertEqual(record["status"], "failed")
        self.assertEqual(w.pending(self.cfg), [])

    def test_lock_wait_sleep_respects_remaining_budget(self):
        with patch.object(w, "maintenance_window"), \
             patch.object(w, "lock", side_effect=[w.Blocked("Another maintenance/recovery process owns the lock"), contextlib.nullcontext()]), \
             patch.object(w.time, "monotonic", side_effect=[0, 29.5]), patch.object(w.time, "sleep") as sleep, \
             patch.object(w, "run"):
            w.run_locked(self.cfg, "fixture.json", True)
        sleep.assert_called_once_with(0.5)

    def test_unrelated_startup_lock_failure_is_not_retried(self):
        with patch.object(w, "maintenance_window"), patch.object(w, "lock", side_effect=w.Blocked("Permission mismatch")), \
             patch.object(w.time, "sleep") as sleep, patch.object(w, "run") as run:
            with self.assertRaisesRegex(w.Blocked, "Permission mismatch"):
                w.run_locked(self.cfg, "fixture.json", True)
        sleep.assert_not_called()
        run.assert_not_called()

    def test_preflight_failure_after_lock_is_not_retried(self):
        with patch.object(w, "maintenance_window"), patch.object(w, "lock", return_value=contextlib.nullcontext()), \
             patch.object(w, "preflight", side_effect=w.Blocked("Startup failed")) as preflight, \
             patch.object(w.time, "sleep") as sleep:
            with self.assertRaisesRegex(w.Blocked, "Startup failed"):
                w.run_locked(self.cfg, "fixture.json", True)
        preflight.assert_called_once()
        sleep.assert_not_called()
        records = list((pathlib.Path(self.cfg["stateRoot"]) / "attempt-log").glob("*.json"))
        self.assertEqual(len(records), 1)
        self.assertEqual(w.read(records[0])["stage"], "preflight")
        self.assertEqual(w.pending(self.cfg), [])

    def test_locked_startup_records_the_bound_permit_path(self):
        permit = pathlib.Path(self.cfg["stateRoot"])/"one-off"/"permit.json"
        permit.parent.mkdir()
        permit.write_text("{}")
        with patch.object(w, "maintenance_window"), patch.object(w, "lock", side_effect=w.Blocked("Permission mismatch")):
            with self.assertRaises(w.Blocked):
                w.run_locked(self.cfg,"fixture.json",True,str(permit))
        record = w.read(next((pathlib.Path(self.cfg["stateRoot"])/"attempt-log").glob("*.json")))
        self.assertEqual(record["onceWindow"],str(permit.resolve()))

    def test_locked_startup_does_not_log_an_unapproved_permit_path(self):
        external = pathlib.Path(self.cfg["stateRoot"])/"private-cookie-value.json"
        with patch.object(w, "maintenance_window"), patch.object(w, "lock", side_effect=ValueError("private-error")):
            with self.assertRaises(ValueError):
                w.run_locked(self.cfg,"fixture.json",True,str(external))
        record = w.read(next((pathlib.Path(self.cfg["stateRoot"])/"attempt-log").glob("*.json")))
        self.assertNotIn("onceWindow",record)
        self.assertNotIn("private-cookie-value",json.dumps(record))

    def test_startup_failure_does_not_log_private_exception_text(self):
        with patch.object(w, "maintenance_window"), \
             patch.object(w, "lock", side_effect=ValueError("private-cookie-value")):
            with self.assertRaises(ValueError):
                w.run_locked(self.cfg, "fixture.json", True)
        record = w.read(next((pathlib.Path(self.cfg["stateRoot"]) / "attempt-log").glob("*.json")))
        self.assertEqual(record["reason"], "ValueError")
        self.assertNotIn("private-cookie-value", json.dumps(record))

    def test_config_cannot_manage_arbitrary_host_task(self):
        self.cfg["tasks"].append("Unrelated task")
        with self.assertRaises(w.Blocked):
            w.validate_config(self.cfg)

    def test_config_cannot_exclude_business_container(self):
        self.cfg["recoveryExcluded"] = {"gying-movie-backend-1": self.original}
        with self.assertRaises(w.Blocked):
            w.validate_config(self.cfg)

    def local_config(self, config):
        root = pathlib.Path(self.temp.name) / "local-ai"
        (root / "scripts").mkdir(parents=True, exist_ok=True)
        (root / ".local").mkdir(exist_ok=True)
        self.cfg["localStart"] = str(root / "scripts" / "start-local.ps1")
        path = root / ".local" / "environment.json"
        w.save(path, config)
        return path

    def test_local_listener_detection_defaults_to_original_ollama_port(self):
        self.local_config({})
        with patch.object(w, "ps", return_value="[11434,5000,5002,3000]"):
            self.assertEqual(w.local_running(self.cfg), ["ollama", "backend", "router", "frontend"])

    def test_local_listener_detection_uses_shared_ollama_port(self):
        self.local_config({"ollamaPort": 21434})
        with patch.object(w, "ps", return_value="[21434,5000,5002,3000]"):
            self.assertEqual(w.local_running(self.cfg), ["ollama", "backend", "router", "frontend"])
        with patch.object(w, "ps", return_value="21434"):
            self.assertEqual(w.local_running(self.cfg), ["ollama"])

    def test_local_listener_detection_does_not_mistake_old_port_for_ollama(self):
        self.local_config({"ollamaPort": 21434})
        with patch.object(w, "ps", return_value="[11434,5000,5002,3000]"):
            self.assertEqual(w.local_running(self.cfg), ["backend", "router", "frontend"])

    def test_local_listener_detection_rejects_invalid_private_configuration(self):
        for value in [True, None, "21434", 21434.0, 1023, 65536, 3000, 5000, 5002]:
            with self.subTest(port=value):
                self.local_config({"ollamaPort": value})
                with patch.object(w, "ps") as ps, self.assertRaises(w.Blocked):
                    w.local_running(self.cfg)
                ps.assert_not_called()
        for value in [[], None, "private-invalid-value"]:
            with self.subTest(config=value):
                self.local_config(value)
                with patch.object(w, "ps") as ps, self.assertRaises(w.Blocked):
                    w.local_running(self.cfg)
                ps.assert_not_called()
        path = self.local_config({})
        path.write_text("private-invalid-json", encoding="utf-8")
        with patch.object(w, "ps") as ps, self.assertRaises(w.Blocked) as error:
            w.local_running(self.cfg)
        self.assertNotIn("private-invalid-json", str(error.exception))
        ps.assert_not_called()
        path.unlink()
        with patch.object(w, "ps") as ps, self.assertRaises(w.Blocked):
            w.local_running(self.cfg)
        ps.assert_not_called()

    def test_stopped_inspect_without_stop_receipt_does_not_allow_recovery(self):
        self.pending()
        with patch.object(w, "boot", return_value="old-boot"), patch.object(w, "ps") as ps:
            with self.assertRaises(w.Blocked):
                w.recover(self.cfg, self.path)
            ps.assert_not_called()

    def test_unrelated_stop_receipt_cannot_authorize_recovery(self):
        self.pending()
        for override in [{"requestId": "request-b"}, {"containerId": "different"}, {"phase": "failed"}, {"boot": "different"}]:
            self.receipt(**override)
            self.assertFalse(w.stop_settled(self.state, self.path))

    def test_completed_exact_rpc_receipt_allows_recovery(self):
        self.pending()
        self.receipt()
        self.assertTrue(w.stop_settled(self.state, self.path))

    def test_changed_container_refuses_start(self):
        self.store()
        with patch.object(w, "boot", return_value="old-boot"), patch.object(w, "ps"), patch.object(w, "cmd"), \
             patch.object(w, "containers", return_value={"gying-movie-backend-1": dict(self.original, id="replacement")}), \
             patch.object(w, "docker") as docker:
            with self.assertRaises(w.Blocked):
                w.recover(self.cfg, self.path)
            docker.assert_not_called()

    def test_only_baseline_local_services_restart(self):
        self.state["baseline"]["containers"] = {}
        self.state["baseline"]["localServices"] = ["ollama", "router"]
        self.store()
        with patch.object(w, "boot", return_value="old-boot"), patch.object(w, "ps"), patch.object(w, "cmd"), \
             patch.object(w, "wait_health", return_value=True), patch.object(w, "local_command") as local:
            w.recover(self.cfg, self.path)
        self.assertEqual([call.args for call in local.call_args_list],
                         [(self.cfg, "Start", "-Service", "ollama"), (self.cfg, "Start", "-Service", "router")])

    def test_dormant_native_service_mode_restored_without_start(self):
        self.state["baseline"]["nativeServices"] = [{"name": "Redis", "state": "Stopped", "startMode": "Auto"},
                                                    {"name": "MySQL", "state": "Running", "startMode": "Auto"}]
        with patch.object(w, "ps") as ps:
            w.pause_dormant_native(self.state)
            w.restore_native_modes(self.state)
        self.assertEqual([c.args[0] for c in ps.call_args_list],
                         ["Set-Service -Name 'Redis' -StartupType Manual", "Set-Service -Name 'Redis' -StartupType Automatic"])

    def test_rpc_worker_uses_infinite_graceful_timeout_and_writes_receipt(self):
        self.pending()
        with patch.object(w, "docker") as docker:
            w.stop_worker(self.cfg, self.path)
        docker.assert_called_once_with(self.cfg, "stop", "--timeout", "-1", self.original["id"], timeout=None)
        self.assertTrue(w.stop_settled(self.state, self.path))

    def test_rpc_failure_never_creates_completed_receipt(self):
        self.pending()
        with patch.object(w, "docker", side_effect=w.Blocked("fixture failure")):
            w.stop_worker(self.cfg, self.path)
        self.assertFalse(w.stop_settled(self.state, self.path))

    def test_controller_dispatches_worker_then_waits_for_its_matching_receipt(self):
        self.store()
        stopped = dict(self.original, running=False)

        def dispatch(*args, **kwargs):
            self.assertEqual(w.read(self.path)["stopped"], [])
            with patch.object(w, "docker") as docker:
                w.stop_worker(self.cfg, self.path)
            docker.assert_called_once_with(self.cfg, "stop", "--timeout", "-1", self.original["id"], timeout=None)

        with patch.object(w, "containers", side_effect=[{"gying-movie-backend-1": self.original},
                                                        {"gying-movie-backend-1": stopped}]), \
             patch.object(w.subprocess, "Popen", side_effect=dispatch) as spawn:
            w.stop(self.cfg, "gying-movie-backend-1", self.original, self.path)
        spawn.assert_called_once()
        self.assertIn("--stop-worker", spawn.call_args.args[0])
        result = w.read(self.path)
        self.assertEqual(result["stopped"], ["gying-movie-backend-1"])
        self.assertNotIn("pendingStop", result)

    def test_off_window_execute_does_not_prepare_or_stop(self):
        with patch.object(w, "assert_window", side_effect=w.Blocked("outside")), patch.object(w, "preflight") as preflight:
            with self.assertRaises(w.Blocked):
                w.run(self.cfg, "fixture.json", True)
            preflight.assert_not_called()

    def test_initial_busy_jobs_wait_for_natural_idle_before_preparation(self):
        baseline = {"at": "fixture"}
        with patch.object(w, "maintenance_window"), \
             patch.object(w, "preflight", side_effect=[w.BusyJobs("busy"), w.BusyJobs("busy"), baseline]) as preflight, \
             patch.object(w.time, "sleep") as sleep:
            self.assertEqual(w.idle_preflight(self.cfg, "fixture.json", None), baseline)
        self.assertEqual(preflight.call_count, 3)
        self.assertEqual([c.args for c in sleep.call_args_list], [(5,), (5,)])
        self.assertFalse(self.path.exists())

    def test_busy_preflight_wait_has_five_minute_deadline(self):
        with patch.object(w, "maintenance_window"), patch.object(w, "preflight", side_effect=w.BusyJobs("busy")), \
             patch.object(w.time, "monotonic", side_effect=[0, 301]), patch.object(w.time, "sleep") as sleep:
            with self.assertRaisesRegex(w.Blocked, "five-minute"):
                w.idle_preflight(self.cfg, "fixture.json", None)
        sleep.assert_not_called()
        self.assertFalse(self.path.exists())

    def test_busy_wait_cannot_cross_the_start_window(self):
        with patch.object(w, "maintenance_window", side_effect=[None, w.Blocked("outside")]), \
             patch.object(w, "preflight", side_effect=w.BusyJobs("busy")) as preflight, \
             patch.object(w.time, "sleep"):
            with self.assertRaisesRegex(w.Blocked, "outside"):
                w.idle_preflight(self.cfg, "fixture.json", None)
        preflight.assert_called_once()
        self.assertFalse(self.path.exists())

    def test_unrelated_preflight_failure_is_not_retried(self):
        with patch.object(w, "maintenance_window"), patch.object(w, "preflight", side_effect=w.Blocked("AC disconnected")), \
             patch.object(w.time, "sleep") as sleep:
            with self.assertRaisesRegex(w.Blocked, "AC disconnected"):
                w.idle_preflight(self.cfg, "fixture.json", None)
        sleep.assert_not_called()

    def test_failed_recovery_retains_retryable_journal(self):
        self.store()
        with patch.object(w, "recover", side_effect=w.Blocked("dependency unavailable")):
            self.assertFalse(w.attempt_recovery(self.cfg, self.path))
        self.assertEqual(w.read(self.path)["phase"], "recovery_failed")
        self.assertEqual(w.pending(self.cfg), [self.path])

    def test_transient_docker_start_failure_rechecks_identity_before_retry(self):
        running = dict(self.original, paused=False, restarting=False)
        stopped = dict(running, running=False)
        with patch.object(w, "containers", side_effect=[{w.BACKEND: stopped}, {w.BACKEND: stopped}, {w.BACKEND: running}]) as inspect, \
             patch.object(w, "docker", side_effect=[w.Blocked("engine not ready"), ""]) as docker, \
             patch.object(w.time, "sleep"):
            w.start_original(self.cfg, w.BACKEND, self.original)
        self.assertEqual(inspect.call_count, 3)
        self.assertEqual([args.args[1:] for args in docker.call_args_list], [("start", self.original["id"])] * 2)

    def test_port_failure_keeps_origin_tasks_paused_but_restores_independent_services(self):
        self.state["baseline"]["containers"][w.OPENCLAW] = self.original
        self.state["baseline"]["localServices"] = ["ollama"]
        self.state["baseline"]["tasks"] = [{"name": w.TUNNEL, "enabled": True, "state": "Running"}]
        self.store()
        def start(c, name, original):
            if name == w.BACKEND:
                raise w.Blocked("host port binding failed")
        with patch.object(w, "boot", return_value="new-boot"), patch.object(w, "ps") as ps, \
             patch.object(w, "start_engine"), patch.object(w, "start_original", side_effect=start), \
             patch.object(w, "local_command") as local, patch.object(w, "wait_health") as health:
            self.assertFalse(w.attempt_recovery(self.cfg, self.path))
        journal = w.read(self.path)
        self.assertEqual(journal["phase"], "recovery_failed")
        self.assertEqual(journal["recoverySteps"][w.BACKEND]["error"], "host port binding failed")
        self.assertEqual(journal["recoverySteps"][w.TUNNEL]["status"], "blocked")
        self.assertEqual(journal["recoverySteps"][w.OPENCLAW]["status"], "ok")
        local.assert_called_once_with(self.cfg, "Start", "-Service", "ollama")
        health.assert_not_called()
        self.assertFalse(any("ScheduledTask" in call.args[0] for call in ps.call_args_list))

    def test_openclaw_failure_does_not_prevent_tunnel_recovery(self):
        self.state["baseline"]["containers"][w.OPENCLAW] = self.original
        self.state["baseline"]["tasks"] = [{"name": w.TUNNEL, "enabled": True, "state": "Running"}]
        self.cfg.update(backendHostPort=18880, healthUrls=["http://127.0.0.1:20241/ready"])
        self.store()
        calls = []
        def start(c, name, original):
            calls.append(name)
            if name == w.OPENCLAW:
                raise w.Blocked("gateway health failed")
        def ps(script, *args):
            if "Start-ScheduledTask" in script:
                calls.append("tunnel")
        with patch.object(w, "boot", return_value="new-boot"), patch.object(w, "ps", side_effect=ps), \
             patch.object(w, "start_engine"), patch.object(w, "start_original", side_effect=start), \
             patch.object(w, "wait_health", return_value=True):
            self.assertFalse(w.attempt_recovery(self.cfg, self.path))
        self.assertEqual(calls, [w.BACKEND, "tunnel", w.OPENCLAW])
        journal = w.read(self.path)
        self.assertTrue(journal["health"]["http://127.0.0.1:20241/ready"])
        self.assertTrue(journal["health"]["http://127.0.0.1:18880" + w.MOVIE_LIST])

    def test_backend_port_repair_is_bound_to_boot_original_image_and_target_port(self):
        self.cfg["backendHostPort"] = 18880
        self.state["stopped"] = [w.BACKEND]
        proof = {"originalId": self.original["id"], "replacementId": "b" * 64,
                 "image": self.original["image"], "oldPort": 8880, "newPort": 18880}
        self.state["backendPortRepair"] = proof
        self.assertEqual(w.recovery_container(self.cfg, self.state, w.BACKEND, True)["id"], "b" * 64)
        with self.assertRaises(w.Blocked):
            w.recovery_container(self.cfg, self.state, w.BACKEND, False)
        for change in [{"image": "wrong"}, {"originalId": "wrong"}, {"newPort": 8880}, {"replacementId": "x" * 64}]:
            self.state["backendPortRepair"] = {**proof, **change}
            with self.assertRaises(w.Blocked):
                w.recovery_container(self.cfg, self.state, w.BACKEND, True)

    def test_journal_outside_state_root_rejected(self):
        self.cfg["stateRoot"] = str(pathlib.Path(self.temp.name) / "private")
        pathlib.Path(self.cfg["stateRoot"]).mkdir()
        self.store()
        with self.assertRaises(w.Blocked):
            w.state_path(self.cfg, self.path)

    def test_restore_does_not_recreate_containers(self):
        self.state["baseline"]["containers"] = {"gying-xunlei-path-probe-20261006": self.original}
        self.cfg["recoveryExcluded"] = {"gying-xunlei-path-probe-20261006": self.original}
        self.store()
        with patch.object(w, "boot", return_value="old-boot"), patch.object(w, "ps"), patch.object(w, "cmd"), \
             patch.object(w, "wait_health", return_value=True), patch.object(w, "docker") as docker:
            w.recover(self.cfg, self.path)
        docker.assert_not_called()

    def test_backup_authentication_rejects_wrong_private_key(self):
        backup = pathlib.Path(self.temp.name) / "backup.json"
        recipient = pathlib.Path(self.temp.name) / "recipient.txt"
        recipient.write_text("age1fixture")
        w.save(backup, {"age_recipient_file": str(recipient)})
        self.cfg.update(backupConfig=str(backup), age="age", ageIdentity="key.txt")
        with patch.object(w.subprocess, "run", side_effect=[Mock(returncode=0, stdout=b"cipher"), Mock(returncode=1, stdout=b"")]):
            with self.assertRaises(w.Blocked):
                w.authenticate_backup_identity(self.cfg)

    @unittest.skipUnless(__import__("os").name == "nt", "Windows byte-lock contract")
    def test_global_lock_blocks_competing_controller(self):
        with w.lock(self.cfg):
            with self.assertRaises(w.Blocked):
                with w.lock(self.cfg):
                    self.fail("second lock acquired")


class OpenClawPortRepairSafety(unittest.TestCase):
    """Explicit same-image replacement receipts; every Docker operation is mocked."""

    def setUp(self):
        self.cfg = {"docker": "docker", "backendHostPort": 18880}
        self.original = {"id": "a" * 64, "image": "sha256:" + "c" * 64,
                         "running": True, "health": "healthy", "exitCode": 0}
        self.replacement = "b" * 64
        self.rollback_name = w.OPENCLAW + "-port-rollback-" + self.original["id"][:12]
        self.old = {
            "Id": self.original["id"], "Image": self.original["image"],
            "Name": "/" + self.rollback_name,
            "State": {"Running": False, "Paused": False, "Restarting": False, "Status": "exited"},
            "Config": {"Image": "ghcr.io/openclaw/openclaw:fixture", "Hostname": "original-host",
                       "Env": ["TZ=Asia/Shanghai", "QQ_TOKEN=private-cookie-value"],
                       "Cmd": ["node", "gateway.mjs"], "Entrypoint": ["entrypoint.sh"],
                       "User": "node", "WorkingDir": "/app",
                       "ExposedPorts": {"18789/tcp": {}, "18790/tcp": {}, "3978/tcp": {}},
                       "Labels": {"com.docker.compose.project": "openclaw"}},
            "HostConfig": {
                "PortBindings": {"18789/tcp": [{"HostIp": "127.0.0.1", "HostPort": "18789"}],
                                 "18790/tcp": [{"HostIp": "127.0.0.1", "HostPort": "18790"}],
                                 "3978/tcp": [{"HostIp": "127.0.0.1", "HostPort": "3978"}]},
                "Binds": ["E:/fixture/auth:/home/node/.config/openclaw:ro"],
                "RestartPolicy": {"Name": "unless-stopped", "MaximumRetryCount": 0},
                "ReadonlyRootfs": False, "CapAdd": ["SYS_NICE"],
                "SecurityOpt": ["no-new-privileges"], "NetworkMode": "openclaw_default"},
            "Mounts": [
                {"Type": "volume", "Name": "openclaw_home", "Source": "/volumes/home/_data",
                 "Destination": "/home/node", "Mode": "z", "RW": True, "Propagation": ""},
                {"Type": "bind", "Name": "", "Source": "E:/fixture/auth",
                 "Destination": "/home/node/.config/openclaw", "Mode": "ro", "RW": False,
                 "Propagation": "rprivate"}],
            "NetworkSettings": {"Networks": {"openclaw_default": {
                "IPAMConfig": {"IPv4Address": "172.20.0.20"}, "Links": None,
                "Aliases": ["gateway", "openclaw-gateway"], "DriverOpts": {"fixture": "same"},
                "GwPriority": 0,
                "EndpointID": "old-volatile-endpoint", "IPAddress": "172.20.0.20"}}}}
        self.new = copy.deepcopy(self.old)
        self.new.update(Id=self.replacement, Name="/" + w.OPENCLAW)
        self.new["Config"]["Image"] = self.original["image"]
        self.new["HostConfig"]["PortBindings"]["3978/tcp"][0]["HostPort"] = "23978"
        self.new["State"]["Status"] = "created"
        self.new["NetworkSettings"]["Networks"]["openclaw_default"]["EndpointID"] = "new-volatile-endpoint"
        self.state = {
            "phase": "recovery_failed", "stopped": [w.OPENCLAW],
            "baseline": {"boot": "old-boot", "containers": {w.OPENCLAW: self.original}},
            "backup": {"status": "complete", "verified": "SHA-256 and authenticated age decryption to null",
                       "directory": "G:/fixture/backup"},
            "openclawPortRepair": {
                "originalId": self.original["id"], "replacementId": self.replacement,
                "image": self.original["image"], "oldPort": 3978, "newPort": 23978,
                "containerPort": "3978/tcp", "hostIp": "127.0.0.1",
                "rollbackName": self.rollback_name, "boot": "new-boot",
                "resourceReadyValidated": True, "resourceReadySha256": "d" * 64,
                "backupDirectory": "G:/fixture/backup", "preservedHashes": w.port_repair_hashes(self.old)}}

    def adopt(self, new_boot=True):
        def inspect(cfg, operation, container_id):
            self.assertEqual(cfg, self.cfg)
            self.assertEqual(operation, "inspect")
            self.assertIn(container_id, (self.original["id"], self.replacement))
            return json.dumps([self.old if container_id == self.original["id"] else self.new])
        with patch.object(w, "boot", return_value="new-boot"), \
             patch.object(w, "docker", side_effect=inspect) as docker:
            result = w.recovery_container(self.cfg, self.state, w.OPENCLAW, new_boot)
        return result, docker

    def assert_receipt_blocked_without_inspect(self, state=None, new_boot=True):
        with patch.object(w, "boot", return_value="new-boot"), patch.object(w, "docker") as docker:
            with self.assertRaises(w.Blocked) as error:
                w.recovery_container(self.cfg, self.state if state is None else state, w.OPENCLAW, new_boot)
        self.assertNotIn("private-cookie-value", str(error.exception))
        docker.assert_not_called()

    def test_valid_receipt_adopts_only_replacement_identity_without_mutating_baseline(self):
        before = copy.deepcopy(self.state)
        result, docker = self.adopt()
        self.assertEqual(result, {**self.original, "id": self.replacement})
        self.assertEqual(self.state, before)
        self.assertEqual([call.args[1:] for call in docker.call_args_list],
                         [("inspect", self.original["id"]), ("inspect", self.replacement)])
        self.assertEqual(self.old["HostConfig"]["PortBindings"]["3978/tcp"][0]["HostPort"], "3978")

    def test_null_oom_default_matches_false_without_mutating_receipt_or_original(self):
        self.old["HostConfig"]["OomKillDisable"] = None
        self.new["HostConfig"]["OomKillDisable"] = False
        self.state["openclawPortRepair"]["preservedHashes"] = w.port_repair_hashes(self.old)
        before_state, before_old, before_new = copy.deepcopy((self.state, self.old, self.new))
        result, _ = self.adopt()
        self.assertEqual(result, {**self.original, "id": self.replacement})
        self.assertEqual(self.state, before_state)
        self.assertEqual(self.old, before_old)
        self.assertEqual(self.new, before_new)
        self.assertIsNone(self.old["HostConfig"]["OomKillDisable"])
        self.assertIs(self.new["HostConfig"]["OomKillDisable"], False)

    def test_true_oom_setting_is_preserved_and_real_boolean_changes_are_rejected(self):
        old_fixture, new_fixture = copy.deepcopy((self.old, self.new))
        for old_value, new_value, allowed in ((None, True, False), (False, True, False),
                                              (True, False, False), (True, None, False),
                                              (True, True, True)):
            with self.subTest(old=old_value, new=new_value):
                self.old, self.new = copy.deepcopy((old_fixture, new_fixture))
                self.old["HostConfig"]["OomKillDisable"] = old_value
                self.new["HostConfig"]["OomKillDisable"] = new_value
                self.state["openclawPortRepair"]["preservedHashes"] = w.port_repair_hashes(self.old)
                if allowed:
                    result, _ = self.adopt()
                    self.assertEqual(result["id"], self.replacement)
                    self.assertIs(self.old["HostConfig"]["OomKillDisable"], True)
                else:
                    with self.assertRaises(w.Blocked):
                        self.adopt()

    def test_oom_default_rejects_strings_numbers_and_other_non_boolean_types(self):
        self.old["HostConfig"]["OomKillDisable"] = None
        self.new["HostConfig"]["OomKillDisable"] = False
        self.state["openclawPortRepair"]["preservedHashes"] = w.port_repair_hashes(self.old)
        old_fixture, new_fixture = copy.deepcopy((self.old, self.new))
        for which in ("old", "new"):
            for invalid in ("false", "true", "private-cookie-value", 0, 1, 0.0, 1.0, [], {}):
                with self.subTest(which=which, value=invalid):
                    self.old, self.new = copy.deepcopy((old_fixture, new_fixture))
                    getattr(self, which)["HostConfig"]["OomKillDisable"] = invalid
                    with self.assertRaises(w.Blocked) as error:
                        self.adopt()
                    self.assertNotIn("private-cookie-value", str(error.exception))

    def test_oom_default_normalization_does_not_default_a_missing_key(self):
        old_fixture, new_fixture = copy.deepcopy((self.old, self.new))
        for old_present, new_present, old_value, new_value in (
                (False, True, None, False), (True, False, None, None),
                (True, False, False, None)):
            with self.subTest(old_present=old_present, new_present=new_present, old_value=old_value):
                self.old, self.new = copy.deepcopy((old_fixture, new_fixture))
                if old_present:
                    self.old["HostConfig"]["OomKillDisable"] = old_value
                if new_present:
                    self.new["HostConfig"]["OomKillDisable"] = new_value
                self.state["openclawPortRepair"]["preservedHashes"] = w.port_repair_hashes(self.old)
                with self.assertRaises(w.Blocked):
                    self.adopt()

    def test_oom_default_does_not_hide_changes_to_any_other_host_setting(self):
        old_fixture, new_fixture = copy.deepcopy((self.old, self.new))
        for key, old_value, new_value in (("ReadonlyRootfs", None, False), ("Privileged", None, False),
                                          ("MemorySwappiness", None, 0),
                                          ("FutureHostSetting", None, False),
                                          ("RestartPolicy", {"Name": "unless-stopped"}, {"Name": "always"})):
            with self.subTest(key=key):
                self.old, self.new = copy.deepcopy((old_fixture, new_fixture))
                self.old["HostConfig"].update(OomKillDisable=None)
                self.new["HostConfig"].update(OomKillDisable=False)
                self.old["HostConfig"][key] = old_value
                self.new["HostConfig"][key] = new_value
                self.state["openclawPortRepair"]["preservedHashes"] = w.port_repair_hashes(self.old)
                with self.assertRaises(w.Blocked):
                    self.adopt()

    def test_missing_repair_keeps_original_without_docker_inspection(self):
        del self.state["openclawPortRepair"]
        with patch.object(w, "docker") as docker:
            self.assertIs(w.recovery_container(self.cfg, self.state, w.OPENCLAW, True), self.original)
        docker.assert_not_called()

    def test_repair_requires_a_new_boot_and_bound_running_baseline(self):
        self.assert_receipt_blocked_without_inspect(new_boot=False)
        for change in ({"running": False}, {"id": "e" * 64}, {"image": "sha256:" + "f" * 64}):
            with self.subTest(change=change):
                state = copy.deepcopy(self.state)
                state["baseline"]["containers"][w.OPENCLAW].update(change)
                self.assert_receipt_blocked_without_inspect(state)
        state = copy.deepcopy(self.state)
        del state["baseline"]["containers"][w.OPENCLAW]
        self.assert_receipt_blocked_without_inspect(state)
        state = copy.deepcopy(self.state)
        state["stopped"] = []
        self.assert_receipt_blocked_without_inspect(state)

    def test_receipt_identity_port_boot_and_resource_proof_are_bound_before_inspect(self):
        for key, invalid in (
                ("originalId", "e" * 64), ("image", "sha256:" + "f" * 64),
                ("replacementId", self.original["id"]), ("replacementId", "x" * 64),
                ("replacementId", None), ("oldPort", 23978), ("newPort", 3978),
                ("containerPort", "18789/tcp"), ("hostIp", "0.0.0.0"),
                ("rollbackName", "unrelated-retained-container"), ("boot", "old-boot"),
                ("resourceReadyValidated", False), ("resourceReadyValidated", 1),
                ("resourceReadySha256", "private-cookie-value"), ("resourceReadySha256", "D" * 64),
                ("resourceReadySha256", int("1" * 64)),
                ("backupDirectory", "G:/fixture/other-backup")):
            with self.subTest(key=key, value=invalid):
                state = copy.deepcopy(self.state)
                state["openclawPortRepair"][key] = invalid
                self.assert_receipt_blocked_without_inspect(state)
        for key in ("resourceReadyValidated", "resourceReadySha256", "backupDirectory"):
            with self.subTest(missing=key):
                state = copy.deepcopy(self.state)
                del state["openclawPortRepair"][key]
                self.assert_receipt_blocked_without_inspect(state)

    def test_backup_must_be_complete_authenticated_and_have_a_real_directory(self):
        for backup in ({}, {"status": "failed"}, {"status": "complete", "verified": "unauthenticated"},
                       {"status": "complete", "verified": "SHA-256 only"},
                       {"status": "complete", "verified": "SHA-256 and authenticated age decryption to null"}):
            with self.subTest(backup=backup):
                state = copy.deepcopy(self.state)
                state["backup"] = {**self.state["backup"], **backup} if backup else {}
                if "directory" not in backup and backup.get("verified") == self.state["backup"]["verified"]:
                    state["backup"].pop("directory", None)
                    state["openclawPortRepair"].pop("backupDirectory", None)
                self.assert_receipt_blocked_without_inspect(state)
        for directory in (None, "", "   ", [], 0):
            with self.subTest(directory=directory):
                state = copy.deepcopy(self.state)
                state["backup"]["directory"] = directory
                state["openclawPortRepair"]["backupDirectory"] = directory
                self.assert_receipt_blocked_without_inspect(state)

    def test_malformed_receipt_backup_and_stopped_shapes_fail_closed(self):
        for key in ("openclawPortRepair", "backup", "stopped"):
            for invalid in (None, "private-cookie-value", 5, [] if key != "stopped" else {}):
                with self.subTest(key=key, value=invalid):
                    state = copy.deepcopy(self.state)
                    state[key] = invalid
                    self.assert_receipt_blocked_without_inspect(state)
        for invalid in (None, "private-cookie-value", [], {}):
            with self.subTest(original=invalid):
                state = copy.deepcopy(self.state)
                state["baseline"]["containers"][w.OPENCLAW] = invalid
                self.assert_receipt_blocked_without_inspect(state)

    def test_actual_images_ids_and_retained_names_must_match_receipt(self):
        for which, key, value in (
                ("old", "Id", "e" * 64), ("new", "Id", "e" * 64),
                ("old", "Image", "sha256:" + "f" * 64), ("new", "Image", "sha256:" + "f" * 64),
                ("old", "Name", "/" + w.OPENCLAW), ("new", "Name", "/candidate-unreviewed")):
            with self.subTest(which=which, key=key):
                original_raw = copy.deepcopy(getattr(self, which))
                getattr(self, which)[key] = value
                with self.assertRaises(w.Blocked):
                    self.adopt()
                setattr(self, which, original_raw)

    def test_retained_original_must_remain_stopped_unpaused_and_not_restarting(self):
        for flag in ("Running", "Paused", "Restarting"):
            with self.subTest(flag=flag):
                self.old["State"][flag] = True
                with self.assertRaises(w.Blocked):
                    self.adopt()
                self.old["State"][flag] = False
        for status in (None, "running", "paused", "restarting", "dead"):
            with self.subTest(status=status):
                self.old["State"]["Status"] = status
                with self.assertRaises(w.Blocked):
                    self.adopt()
        self.old["State"]["Status"] = "exited"

    def test_only_single_loopback_3978_binding_may_change(self):
        for which, port, bindings in (
                ("old", "3978/tcp", None),
                ("old", "3978/tcp", [{"HostIp": "0.0.0.0", "HostPort": "3978"}]),
                ("old", "3978/tcp", [{"HostIp": "127.0.0.1", "HostPort": "23978"}]),
                ("old", "3978/tcp", [{"HostIp": "127.0.0.1", "HostPort": "3978"}] * 2),
                ("new", "3978/tcp", [{"HostIp": "0.0.0.0", "HostPort": "23978"}]),
                ("new", "3978/tcp", [{"HostIp": "127.0.0.1", "HostPort": "3978"}]),
                ("new", "18789/tcp", [{"HostIp": "127.0.0.1", "HostPort": "28789"}]),
                ("new", "18790/tcp", [{"HostIp": "127.0.0.1", "HostPort": "28790"}])):
            with self.subTest(which=which, port=port, bindings=bindings):
                original_raw = copy.deepcopy(getattr(self, which))
                getattr(self, which)["HostConfig"]["PortBindings"][port] = bindings
                with self.assertRaises(w.Blocked):
                    self.adopt()
                setattr(self, which, original_raw)
        self.new["HostConfig"]["PortBindings"]["9999/tcp"] = [{"HostIp": "127.0.0.1", "HostPort": "9999"}]
        with self.assertRaises(w.Blocked):
            self.adopt()

    def test_environment_mount_network_and_host_settings_are_preserved(self):
        variants = []
        changed = copy.deepcopy(self.new)
        changed["Config"]["Env"][1] = "QQ_TOKEN=changed"
        variants.append(changed)
        changed = copy.deepcopy(self.new)
        changed["HostConfig"]["RestartPolicy"]["Name"] = "always"
        variants.append(changed)
        for key, value in (("Source", "E:/fixture/other-auth"), ("RW", True), ("Mode", "rw"),
                           ("Destination", "/home/node/.config/unrelated"), ("Propagation", "rshared")):
            changed = copy.deepcopy(self.new)
            changed["Mounts"][1][key] = value
            variants.append(changed)
        for key, value in (("Aliases", ["unrelated"]), ("IPAMConfig", {"IPv4Address": "172.20.0.21"}),
                           ("DriverOpts", {"fixture": "changed"}), ("Links", ["another:link"]),
                           ("GwPriority", 1)):
            changed = copy.deepcopy(self.new)
            changed["NetworkSettings"]["Networks"]["openclaw_default"][key] = value
            variants.append(changed)
        for index, changed in enumerate(variants):
            with self.subTest(index=index):
                self.new = changed
                with self.assertRaises(w.Blocked):
                    self.adopt()

    def test_forged_hashes_cannot_authorize_changed_parameters(self):
        self.state["openclawPortRepair"]["preservedHashes"]["config"] = "0" * 64
        with self.assertRaises(w.Blocked):
            self.adopt()
        self.state["openclawPortRepair"]["preservedHashes"] = w.port_repair_hashes(self.old)
        self.old["Config"]["Env"][1] = "QQ_TOKEN=private-cookie-value-tampered"
        self.new["Config"]["Env"][1] = self.old["Config"]["Env"][1]
        with self.assertRaises(w.Blocked):
            self.adopt()
        self.new["Config"]["Env"][1] = "QQ_TOKEN=another-changed-value"
        self.state["openclawPortRepair"]["preservedHashes"] = w.port_repair_hashes(self.new)
        with self.assertRaises(w.Blocked):
            self.adopt()

    def test_mount_alias_order_and_volatile_network_fields_do_not_change_preservation(self):
        self.new["Mounts"].reverse()
        self.new["NetworkSettings"]["Networks"]["openclaw_default"]["Aliases"].reverse()
        self.new["NetworkSettings"]["Networks"]["openclaw_default"]["IPAddress"] = "172.20.0.99"
        result, _ = self.adopt()
        self.assertEqual(result["id"], self.replacement)
        hashes = w.port_repair_hashes(self.old)
        self.assertEqual(set(hashes), {"config", "host", "mounts", "networks"})
        self.assertTrue(all(__import__("re").fullmatch("[0-9a-f]{64}", value) for value in hashes.values()))
        self.assertNotIn("private-cookie-value", json.dumps(hashes))

    def test_malformed_docker_inspect_is_a_sanitized_blocker(self):
        for body in ("private-cookie-value", "[]", "{}", "null", '["private-cookie-value"]', "[null]"):
            with self.subTest(body=body):
                with patch.object(w, "boot", return_value="new-boot"), patch.object(w, "docker", return_value=body):
                    with self.assertRaises(w.Blocked) as error:
                        w.recovery_container(self.cfg, self.state, w.OPENCLAW, True)
                self.assertNotIn("private-cookie-value", str(error.exception))
        for key, invalid in (("Config", None), ("Config", []), ("HostConfig", None), ("HostConfig", []),
                             ("Mounts", {}), ("Mounts", [None]), ("NetworkSettings", None),
                             ("State", None), ("State", []),
                             ("NetworkSettings", {"Networks": []}),
                             ("NetworkSettings", {"Networks": {"private-cookie-value": None}}),
                             ("NetworkSettings", {"Networks": {"fixture": {"Aliases": "invalid"}}}),
                             ("NetworkSettings", {"Networks": {"fixture": {"Aliases": [1]}}})):
            with self.subTest(key=key, invalid=invalid):
                original_raw = copy.deepcopy(self.new)
                self.new[key] = invalid
                with self.assertRaises(w.Blocked) as error:
                    self.adopt()
                self.assertNotIn("private-cookie-value", str(error.exception))
                self.new = original_raw
        for bindings in (None, [], "private-cookie-value", 5):
            with self.subTest(bindings=bindings):
                original_raw = copy.deepcopy(self.old)
                self.old["HostConfig"]["PortBindings"] = bindings
                with self.assertRaises(w.Blocked) as error:
                    self.adopt()
                self.assertNotIn("private-cookie-value", str(error.exception))
                self.old = original_raw

    def test_openclaw_receipt_does_not_change_backend_adoption_behavior(self):
        backend = {**self.original, "id": "e" * 64}
        self.state["baseline"]["containers"][w.BACKEND] = backend
        self.state["stopped"].append(w.BACKEND)
        self.state["backendPortRepair"] = {
            "originalId": backend["id"], "replacementId": "f" * 64, "image": backend["image"],
            "oldPort": 8880, "newPort": 18880}
        with patch.object(w, "docker") as docker:
            result = w.recovery_container(self.cfg, self.state, w.BACKEND, True)
        self.assertEqual(result, {**backend, "id": "f" * 64})
        docker.assert_not_called()


if __name__ == "__main__":
    unittest.main()
