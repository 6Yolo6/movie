import http.client
import importlib.util
import queue
import threading
import unittest
from unittest.mock import patch

from crawler.service_activity import ActivityMonitor


SOURCE_DEPENDENCIES_AVAILABLE = all(importlib.util.find_spec(name) is not None
                                    for name in ("requests", "pymysql", "minio"))


class ActivityMonitorTest(unittest.TestCase):
    def setUp(self):
        self.now = 0
        self.records = []
        self.monitor = ActivityMonitor(True, self.records.append, lambda: self.now, lambda: 1)

    def test_overlap_is_union_and_completion_is_exactly_once(self):
        first = self.monitor.begin("GET", "search")
        self.now = 10
        second = self.monitor.begin("GET", "catalog")
        self.now = 20
        self.monitor.finish(first, 200)
        self.monitor.finish(first, 500)
        self.now = 30
        self.monitor.finish(second, 502)
        self.now = 50
        snapshot = self.monitor.snapshot()
        self.assertEqual(30, snapshot["busyNs"])
        self.assertEqual(2, snapshot["peakActive"])
        self.assertEqual(0, snapshot["active"])
        self.assertEqual(1, snapshot["requests"]["GET:search"]["finished"])
        self.assertEqual(1, snapshot["requests"]["GET:catalog"]["5xx"])

    def test_health_is_counted_separately_and_connections_include_keep_alive(self):
        self.monitor.connection_open()
        token = self.monitor.begin("GET", "health")
        self.now = 10
        self.monitor.finish(token, 200)
        self.now = 40
        self.monitor.connection_close()
        snapshot = self.monitor.snapshot()
        self.assertEqual(0, snapshot["busyNs"])
        self.assertEqual(40, snapshot["connectionBusyNs"])
        self.assertEqual(0, snapshot["connections"])
        self.assertEqual(1, snapshot["requests"]["GET:health"]["2xx"])

    def test_labels_are_bounded_and_do_not_retain_inputs(self):
        for index in range(1000):
            token = self.monitor.begin("PRIVATE-" + str(index), "/account-secret-" + str(index))
            self.monitor.finish(token, 401, "aborted")
        snapshot = self.monitor.snapshot()
        self.assertEqual(["OTHER:other"], list(snapshot["requests"]))
        self.assertEqual(1000, snapshot["requests"]["OTHER:other"]["aborted"])
        self.assertNotIn("secret", str(snapshot))

    def test_poll_is_bounded_and_output_failure_does_not_break_requests(self):
        self.monitor.poll("start")
        self.now = 59_999_999_999
        self.monitor.poll()
        self.assertEqual(1, len(self.records))
        self.now = 60_000_000_000
        self.monitor.poll()
        self.assertEqual(2, len(self.records))
        self.monitor._emit = lambda row: (_ for _ in ()).throw(OSError("fixture"))
        self.monitor.poll("stop")
        self.assertEqual(1, self.monitor.snapshot()["emitFailures"])

    def test_disabled_does_not_store_labels_or_emit(self):
        monitor = ActivityMonitor(False, self.records.append)
        self.assertIsNone(monitor.begin("GET", "search"))
        monitor.finish(None)
        monitor.connection_open()
        monitor.poll("start")
        self.assertEqual([], self.records)
        self.assertEqual({}, monitor.snapshot()["requests"])

    def test_output_backpressure_uses_only_one_pending_summary(self):
        monitor = ActivityMonitor(True)
        monitor._writer = object()
        monitor._pending.put_nowait({"occupied": True})
        monitor.poll("start")
        self.assertEqual(1, monitor.snapshot()["emitFailures"])
        self.assertEqual({"occupied": True}, monitor._pending.get_nowait())
        with self.assertRaises(queue.Empty):
            monitor._pending.get_nowait()

    def test_stop_writer_failure_cannot_block_business_shutdown(self):
        monitor = ActivityMonitor(True)
        entered = threading.Event()
        release = threading.Event()
        def blocked_output(*args, **kwargs):
            entered.set()
            release.wait(timeout=5)
        with patch("builtins.print", side_effect=blocked_output):
            monitor.poll("start")
            self.assertTrue(entered.wait(timeout=2))
            monitor.close()
            self.assertTrue(monitor._writer.is_alive())
            release.set()
            monitor._writer.join(timeout=2)
        self.assertFalse(monitor._writer.is_alive())

    def test_parallel_requests_preserve_counts(self):
        def work():
            for unused in range(200):
                self.monitor.finish(self.monitor.begin("POST", "ingest"), 200)
        threads = [threading.Thread(target=work) for unused in range(8)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        row = self.monitor.snapshot()["requests"]["POST:ingest"]
        self.assertEqual(1600, row["started"])
        self.assertEqual(row["started"], row["finished"])
        self.assertEqual(0, row["active"])


class ActivityHttpTest(unittest.TestCase):
    @unittest.skipUnless(SOURCE_DEPENDENCIES_AVAILABLE, "source runtime dependencies are unavailable in this host interpreter")
    def test_real_http_keep_alive_auth_and_routes_have_equal_responses(self):
        from crawler import gying_crawler as source
        records = []
        with patch.dict(source.os.environ, {"GYING_ACTIVITY_ENABLED": "true"}):
            server = source.BoundedThreadingHTTPServer(("127.0.0.1", 0), source.GyingSourceApiHandler)
        server.activity._emit = records.append
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with patch.object(source, "API_TOKEN", "fixture-only-token"), patch.object(source, "fetch_download_resources", return_value=[]):
                connection = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=5)
                connection.request("GET", "/health?private=do-not-log")
                response = connection.getresponse()
                self.assertEqual(200, response.status)
                self.assertEqual(b'{"ok": true}', response.read())
                connection.request("GET", "/account")
                response = connection.getresponse()
                self.assertEqual(401, response.status)
                response.read()
                connection.request("GET", "/resources/mv/PRIVATE123", headers={"X-Internal-Token": "fixture-only-token"})
                response = connection.getresponse()
                self.assertEqual(200, response.status)
                self.assertEqual(b'{"resources": []}', response.read())
                connection.close()
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)
        snapshot = server.activity.snapshot()
        self.assertEqual(0, snapshot["active"])
        self.assertEqual(0, snapshot["connections"])
        self.assertEqual(1, snapshot["requests"]["GET:resources"]["2xx"])
        self.assertEqual(1, snapshot["requests"]["GET:account"]["4xx"])
        self.assertNotIn("PRIVATE123", str(snapshot))
        self.assertNotIn("do-not-log", str(snapshot))


if __name__ == "__main__":
    unittest.main()
