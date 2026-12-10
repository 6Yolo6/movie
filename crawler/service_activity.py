import json
import queue
import threading
import time
import uuid


ROUTES = frozenset(("health", "recent", "weekly-popular", "catalog", "resources", "torrent-file",
                    "bt", "search", "series", "my-resources", "account", "movie", "ingest",
                    "poster", "publish", "update", "other"))


class ActivityMonitor:
    def __init__(self, enabled=False, emit=None, clock=time.monotonic_ns, wall=time.time):
        self.enabled = enabled
        self._emit = emit or self._enqueue
        self._clock = clock
        self._wall = wall
        self._lock = threading.Lock()
        self._generation = uuid.uuid4().hex
        self._started = clock()
        self._updated = self._started
        self._last_emit = self._started
        self._busy_ns = 0
        self._connection_ns = 0
        self._active = 0
        self._connections = 0
        self._peak_active = 0
        self._peak_connections = 0
        self._emit_failures = 0
        self._rows = {}
        self._pending = queue.Queue(maxsize=1)
        self._writer = None
        self._writer_stop = threading.Event()

    def _enqueue(self, row):
        if self._writer is None:
            self._writer = threading.Thread(target=self._write_pending, name="activity-output", daemon=True)
            self._writer.start()
        try:
            self._pending.put_nowait(row)
            return True
        except queue.Full:
            return False

    def _write_pending(self):
        while True:
            row = self._pending.get()
            try:
                if row is None:
                    return
                print(json.dumps(row, separators=(",", ":")), flush=True)
            except Exception:
                with self._lock:
                    self._emit_failures += 1
            finally:
                self._pending.task_done()
            if self._writer_stop.is_set() and self._pending.empty():
                return

    def close(self):
        self.poll("stop")
        self._writer_stop.set()
        if self._writer is not None and self._writer.is_alive():
            try:
                self._pending.put_nowait(None)
            except queue.Full:
                pass
            self._writer.join(timeout=0.2)

    def _advance(self, now):
        elapsed = max(0, now - self._updated)
        if self._active:
            self._busy_ns += elapsed
        if self._connections:
            self._connection_ns += elapsed
        self._updated = now

    def begin(self, method, route):
        if not self.enabled:
            return None
        method = method if method in ("GET", "POST") else "OTHER"
        route = route if route in ROUTES else "other"
        with self._lock:
            now = self._clock()
            self._advance(now)
            key = method + ":" + route
            row = self._rows.setdefault(key, {"started": 0, "finished": 0, "active": 0, "peak": 0,
                                              "complete": 0, "aborted": 0, "error": 0,
                                              "2xx": 0, "3xx": 0, "4xx": 0, "5xx": 0, "other": 0,
                                              "durationNs": 0, "maxDurationNs": 0})
            row["started"] += 1
            row["active"] += 1
            row["peak"] = max(row["peak"], row["active"])
            if route != "health":
                self._active += 1
                self._peak_active = max(self._peak_active, self._active)
            return [key, now, route != "health", False]

    def finish(self, token, status=0, outcome="complete"):
        if token is None:
            return
        with self._lock:
            if token[3]:
                return
            token[3] = True
            now = self._clock()
            self._advance(now)
            row = self._rows[token[0]]
            elapsed = max(0, now - token[1])
            row["active"] -= 1
            row["finished"] += 1
            row[outcome if outcome in ("complete", "aborted", "error") else "error"] += 1
            bucket = str(status // 100) + "xx" if isinstance(status, int) and 200 <= status < 600 else "other"
            row[bucket] += 1
            row["durationNs"] += elapsed
            row["maxDurationNs"] = max(row["maxDurationNs"], elapsed)
            if token[2]:
                self._active -= 1

    def connection_open(self):
        if not self.enabled:
            return
        with self._lock:
            self._advance(self._clock())
            self._connections += 1
            self._peak_connections = max(self._peak_connections, self._connections)

    def connection_close(self):
        if not self.enabled:
            return
        with self._lock:
            self._advance(self._clock())
            self._connections -= 1

    def snapshot(self, phase="sample"):
        with self._lock:
            now = self._clock()
            self._advance(now)
            return {"event": "service_activity", "schema": 1, "service": "source",
                    "generation": self._generation, "phase": phase if phase in ("start", "sample", "stop") else "sample",
                    "epochMs": int(self._wall() * 1000), "uptimeNs": max(0, now - self._started),
                    "busyNs": self._busy_ns, "connectionBusyNs": self._connection_ns,
                    "active": self._active, "peakActive": self._peak_active,
                    "connections": self._connections, "peakConnections": self._peak_connections,
                    "emitFailures": self._emit_failures,
                    "requests": {key: dict(row) for key, row in self._rows.items()}}

    def poll(self, phase="sample"):
        if not self.enabled:
            return
        now = self._clock()
        if phase == "sample" and now - self._last_emit < 60_000_000_000:
            return
        self._last_emit = now
        try:
            if self._emit(self.snapshot(phase)) is False:
                with self._lock:
                    self._emit_failures += 1
        except Exception:
            with self._lock:
                self._emit_failures += 1
