"""Graceful weekly Windows maintenance. Default is read-only; never force-kill services."""
import argparse
import base64
import contextlib
import ctypes
import datetime as dt
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import uuid
from pathlib import Path
import urllib.request

STOP = ["gying-movie-nginx-1", "gying-movie-frontend-1", "openclaw-openclaw-gateway-1",
        "gying-movie-backend-1", "gying-movie-social-publisher-1", "gying-movie-gying-source-1",
        "gying-movie-quark-auto-save-1", "gying-xunlei-path-probe-20261006",
        "gying-movie-pansou-1", "minio-server", "gying-movie-redis-1"]
START = ["gying-movie-redis-1", "minio-server", "gying-movie-pansou-1",
         "gying-movie-quark-auto-save-1", "gying-movie-gying-source-1",
         "gying-movie-social-publisher-1", "gying-movie-backend-1",
         "gying-movie-frontend-1", "gying-movie-nginx-1",
         "openclaw-openclaw-gateway-1", "gying-xunlei-path-probe-20261006"]
BUSY = {"resource_hub_task": ["RUNNING"],
        "quark_transfer_task": ["RUNNING", "TRANSFERRING", "SHARING", "PROCESSING"],
        "xunlei_transfer_task": ["RUNNING", "TRANSFERRING", "SHARING", "PROCESSING"],
        "social_post_log": ["PREPARING", "PUBLISHING"],
        "qq_transfer_cleanup_job": ["RUNNING", "PROCESSING"],
        "baidu_transfer_task": ["RUNNING", "TRANSFERRING", "SHARING", "PROCESSING"],
        "baidu_temporary_cleanup_job": ["RUNNING", "PROCESSING"]}
LOCAL = {"ollama": 11434, "backend": 5000, "router": 5002, "frontend": 3000}
DONE = {"recovered", "cancelled"}
TASK_NAMES = {"GYing Cloudflare Tunnel", "GYing QQ Channel Auto Post", "GYing Xunlei Token Sync"}
BACKEND = "gying-movie-backend-1"
FRONTEND = "gying-movie-frontend-1"
NGINX = "gying-movie-nginx-1"
OPENCLAW = "openclaw-openclaw-gateway-1"
TUNNEL = "GYing Cloudflare Tunnel"
MOVIE_LIST = "/api/movies/list?page=1&size=1"
STALE_ROWS = [
    {"table": "resource_hub_task", "id": "3426", "status": "RUNNING", "updated_at": "2026-09-28 19:56:43"},
    {"table": "xunlei_transfer_task", "id": "434", "status": "RUNNING", "updated_at": "2026-09-28 20:45:54"},
]
CST = dt.timezone(dt.timedelta(hours=8))

class Blocked(RuntimeError):
    pass

class BusyJobs(Blocked):
    pass

def now():
    return dt.datetime.now(dt.timezone.utc).isoformat()

def read(path):
    return json.loads(Path(path).read_text(encoding="utf-8-sig"))

def save(path, obj):
    path = Path(path)
    temp = path.with_name(path.name + "." + uuid.uuid4().hex + ".tmp")
    with temp.open("w", encoding="utf-8") as stream:
        json.dump(obj, stream, ensure_ascii=False, indent=2)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(temp, path)

def cmd(args, timeout=60, check=True):
    try:
        result = subprocess.run(args, capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise Blocked("Command timeout: " + Path(args[0]).name)
    if check and result.returncode:
        detail = ""
        if Path(args[0]).name.lower() in {"docker", "docker.exe"}:
            stderr = result.stderr.decode("utf-8", errors="replace").lower()
            # Keep useful diagnostics without persisting raw command output or arguments.
            if any(text in stderr for text in ("access permissions", "ports are not available", "failed to bind host port", "address already in use")):
                detail = " (host port binding failed; check Windows TCP exclusions and listeners)"
            elif any(text in stderr for text in ("cannot connect", "error during connect", "the system cannot find the file specified")):
                detail = " (Docker engine unavailable)"
        raise Blocked("Command failed: " + Path(args[0]).name + " exit " + str(result.returncode) + detail)
    return result.stdout.decode("utf-8", errors="replace").strip()

def ps(script, timeout=60):
    script = "$ErrorActionPreference='Stop';[Console]::OutputEncoding=[Text.UTF8Encoding]::new();" + script
    encoded = base64.b64encode(script.encode("utf-16le")).decode()
    return cmd(["powershell.exe", "-NoProfile", "-EncodedCommand", encoded], timeout)

def q(value):
    return "'" + str(value).replace("'", "''") + "'"

def boot():
    return ps("(Get-CimInstance Win32_OperatingSystem).LastBootUpTime.ToUniversalTime().ToString('o')")

def healthy(url):
    try:
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        # Cloudflare rejects urllib's default User-Agent (1010) even when
        # the same public entry point is healthy for browser clients.
        request = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
        with opener.open(request, timeout=5) as response:
            return response.status == 200
    except Exception:
        return False

def docker(c, *args, timeout=60):
    return cmd([c["docker"], *args], timeout)

def containers(c, target=None):
    ids = [target] if target else docker(c, "ps", "-aq").split()
    if not ids:
        raise Blocked("No existing containers")
    # Narrow projection: never collect environment variables or credentials.
    template = '{{json .Name}}|{{json .Id}}|{{json .Image}}|{{json .State}}|{{json .HostConfig.RestartPolicy.Name}}'
    rows = docker(c, "inspect", "--format", template, *ids).splitlines()
    result = {}
    for line in rows:
        name, cid, image, state, restart = [json.loads(part) for part in line.split("|", 4)]
        result[name.lstrip("/")] = {"id": cid, "image": image, "running": state["Running"],
            "paused": state["Paused"], "restarting": state["Restarting"],
            "exitCode": state["ExitCode"], "started": state["StartedAt"],
            "health": state.get("Health", {}).get("Status"), "restart": restart}
    return result

LINUX_SIGNALS = dict(zip(
    ["HUP", "INT", "QUIT", "ILL", "TRAP", "ABRT", "BUS", "FPE", "KILL", "USR1", "SEGV",
     "USR2", "PIPE", "ALRM", "TERM", "STKFLT", "CHLD", "CONT", "STOP", "TSTP", "TTIN",
     "TTOU", "URG", "XCPU", "XFSZ", "VTALRM", "PROF", "WINCH", "IO", "PWR", "SYS"],
    range(1, 32)))
PID1_SIGNAL_PROBE = "cat /proc/1/status; printf '\\nPID1Exe: '; readlink /proc/1/exe || true"


def stop_signal(value):
    # The controller runs on Windows; its signal module does not use Linux numbers.
    text = "TERM" if value in (None, "") else str(value).upper().removeprefix("SIG")
    number = int(text) if text.isdecimal() else LINUX_SIGNALS.get(text)
    if number not in LINUX_SIGNALS.values() or number in (9, 19):
        raise Blocked("Unsupported or non-graceful Docker StopSignal")
    return number, "SIG" + next(name for name, value in LINUX_SIGNALS.items() if value == number)


def container_signal_proof(c, name, original):
    # Docker's API can omit both default-valued keys entirely.
    template = '{{json .Id}}|{{json .Image}}|{{json (index .Config "StopSignal")}}|{{json (index .HostConfig "Init")}}'
    try:
        cid, image, configured_signal, configured_init = [json.loads(part) for part in
            docker(c, "inspect", "--format", template, original["id"], timeout=15).split("|", 3)]
        if cid != original["id"] or image != original["image"]:
            raise Blocked("Container identity changed during stop-signal preflight")
        if configured_init is not None and not isinstance(configured_init, bool):
            raise ValueError("Invalid Init field")
        number, signal_name = stop_signal(configured_signal)
        raw = docker(c, "exec", original["id"], "sh", "-c", PID1_SIGNAL_PROBE, timeout=15)
        fields = {key: value.strip() for line in raw.splitlines()
                  for key, colon, value in [line.partition(":")] if colon}
        if not fields.get("PID1Exe"):
            # Without CAP_SYS_PTRACE, UID 0 cannot inspect a different owner's exe.
            # Read as the actual PID1 owner, including root-owned init wrappers.
            owner = fields["Uid"].split()[0]
            if not owner.isdecimal():
                raise ValueError("Invalid PID1 owner")
            raw = docker(c, "exec", "--user", owner, original["id"], "sh", "-c", PID1_SIGNAL_PROBE, timeout=15)
            fields = {key: value.strip() for line in raw.splitlines()
                      for key, colon, value in [line.partition(":")] if colon}
        process = fields["Name"]
        executable = fields["PID1Exe"].rsplit("/", 1)[-1]
        if not process or not executable or any(not fields[key] for key in ("SigCgt", "SigIgn", "SigBlk")):
            raise ValueError("Missing PID1 field")
        caught, ignored, blocked = [int(fields[key], 16) for key in ("SigCgt", "SigIgn", "SigBlk")]
        if any(value < 0 or value >= 1 << 64 for value in (caught, ignored, blocked)):
            raise ValueError("Invalid signal mask")
    except Blocked:
        raise
    except (KeyError, TypeError, ValueError):
        raise Blocked("Cannot read Docker StopSignal/Init or Linux PID1 signal fields") from None
    bit = 1 << (number - 1)
    # Tini receives blocked signals with sigwait and forwards them to a non-PID1 child.
    # An Init flag alone does not prove that an init process is actually running.
    observed_init = executable in {"tini", "tini-static", "docker-init"}
    if configured_init and not observed_init:
        raise Blocked("Configured Docker init is not the observed PID1 executable")
    if ignored & bit:
        raise Blocked("PID1 " + process + " ignores " + signal_name)
    if not observed_init and blocked & bit:
        raise Blocked("PID1 " + process + " blocks " + signal_name)
    if not observed_init and not caught & bit:
        raise Blocked("PID1 " + process + " has no handler for " + signal_name +
                      "; Linux PID1 cannot rely on its default termination action")
    # Necessary signal-delivery check; completed application draining still needs the stop receipt.
    return {"signal": signal_name, "pid1": process,
            "receiver": "init-forwarder" if observed_init else "handler"}


def validate_stop_signals(c, current):
    proofs, failures = {}, []
    for name, original in current.items():
        if not original["running"] or name in c.get("recoveryExcluded", {}):
            continue  # The reviewed diagnostic stops its verified tail child instead.
        try:
            proofs[name] = container_signal_proof(c, name, original)
        except Blocked as error:
            failures.append(name + ": " + str(error))
    if failures:
        raise Blocked("Stop-signal preflight failed before any service stop: " + "; ".join(failures))
    return proofs


def tasks(c):
    raw = ps("@(Get-ScheduledTask -TaskName " + ",".join(q(n) for n in c["tasks"]) +
             " | ForEach-Object {[PSCustomObject]@{name=$_.TaskName;enabled=$_.Settings.Enabled;state=[string]$_.State}})|ConvertTo-Json -Compress")
    data = json.loads(raw)
    return data if isinstance(data, list) else [data]

def active(rows, ignored):
    allow = {(r["table"], str(r["id"]), r["status"], r["updated_at"]) for r in ignored}
    return [r for r in rows if (r["table"], str(r["id"]), r["status"], r["updated_at"]) not in allow]

def jobs(c):
    statements = []
    for table, states in BUSY.items():
        values = ",".join("'" + s + "'" for s in states)
        statements.append("SELECT '" + table + "',id,status,DATE_FORMAT(updated_at,'%Y-%m-%d %H:%i:%s') FROM " +
                          table + " WHERE status IN (" + values + ")")
    sql = "SET SESSION TRANSACTION READ ONLY;START TRANSACTION READ ONLY;" + " UNION ALL ".join(statements) + ";ROLLBACK;"
    raw = cmd([c["mysql"], "--defaults-extra-file=" + c["mysqlDefaults"], "--batch", "--raw",
               "--skip-column-names", "--default-character-set=utf8mb4", "gying", "-e", sql])
    return [dict(zip(["table", "id", "status", "updated_at"], line.split("\t"))) for line in raw.splitlines()]

def assert_idle(c):
    busy = active(jobs(c), c["ignoredStaleRows"])
    if busy:
        raise BusyJobs("Active business jobs: " + json.dumps(busy))

def pending(c):
    return [p for p in sorted(Path(c["stateRoot"]).glob("*/state.json")) if read(p)["phase"] not in DONE]

@contextlib.contextmanager
def lock(c):
    """OS byte lock is released even if the controller crashes; never use PID-only locks."""
    import msvcrt
    root = Path(c["stateRoot"])
    root.mkdir(parents=True, exist_ok=True)
    with (root / "maintenance.lock").open("a+b") as handle:
        handle.seek(0)
        try:
            msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
        except OSError:
            raise Blocked("Another maintenance/recovery process owns the lock")
        try:
            yield
        finally:
            handle.seek(0)
            msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)

def within_window(value, final=False):
    value = value.astimezone(CST)
    minutes = value.hour * 60 + value.minute
    return value.date() >= dt.date(2026, 10, 25) and value.weekday() == 6 and 570 <= minutes < (630 if final else 580)

def assert_window(final=False):
    if not within_window(dt.datetime.now(dt.timezone.utc), final):
        raise Blocked("Outside Sunday 09:30 maintenance window; no catch-up reboot")

def local_running(c):
    # Read the same private configuration as local-common.ps1; keep one port source.
    try:
        config_path = Path(c["localStart"]).resolve().parents[1] / ".local" / "environment.json"
        config = read(config_path)
        if not isinstance(config, dict):
            raise ValueError()
        port = config.get("ollamaPort", LOCAL["ollama"])
    except (OSError, ValueError, TypeError, KeyError, IndexError):
        raise Blocked("Local AI environment configuration unavailable or invalid") from None
    if type(port) is not int or not 1024 <= port <= 65535 or port in {3000, 5000, 5002}:
        raise Blocked("Local AI ollamaPort must be an integer from 1024 through 65535, distinct from application ports")
    service_ports = {**LOCAL, "ollama": port}
    raw = ps("@(Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue | Select-Object -ExpandProperty LocalPort -Unique)|ConvertTo-Json -Compress")
    ports = json.loads(raw or "[]")
    if isinstance(ports, int):
        ports = [ports]
    return [name for name, port in service_ports.items() if port in ports]

def local_command(c, kind, *args):
    return cmd(["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                c["local" + kind], *args], timeout=None if kind == "Stop" else 300)


def native_baseline():
    return json.loads(ps("@(Get-CimInstance Win32_Service | Where-Object {$_.Name -in @('MySQL','mysqlzt','Redis')} | ForEach-Object {[PSCustomObject]@{name=$_.Name;state=$_.State;startMode=$_.StartMode}})|ConvertTo-Json -Compress"))

def pause_dormant_native(state):
    # Auto services already stopped by the operator must not wake up on reboot.
    for item in state["baseline"].get("nativeServices", []):
        if item["state"] == "Stopped" and item["startMode"] == "Auto":
            ps("Set-Service -Name " + q(item["name"]) + " -StartupType Manual")

def restore_native_modes(state):
    for item in state["baseline"].get("nativeServices", []):
        if item["state"] == "Stopped" and item["startMode"] == "Auto":
            ps("Set-Service -Name " + q(item["name"]) + " -StartupType Automatic")

def authenticate_backup_identity(c):
    # A tiny random ciphertext verifies that the configured key can decrypt
    # this backup recipient before any service stops. Nothing is persisted.
    recipient_file = read(c["backupConfig"])["age_recipient_file"]
    recipient = Path(recipient_file).read_text(encoding="utf-8-sig").strip()
    probe = os.urandom(64)
    encrypted = subprocess.run([c["age"], "-r", recipient], input=probe,
                               capture_output=True, timeout=30)
    if encrypted.returncode:
        raise Blocked("Backup recipient verification failed")
    decrypted = subprocess.run([c["age"], "-d", "-i", c["ageIdentity"]],
                               input=encrypted.stdout, capture_output=True, timeout=30)
    if decrypted.returncode or decrypted.stdout != probe:
        raise Blocked("Backup recipient/identity mismatch")

def preflight(c, admin=False, require_idle=True):
    validate_config(c)
    if os.environ.get("COMPUTERNAME", "").upper() != c["host"].upper():
        raise Blocked("Maintenance configured for a different host")
    if ps("(Get-TimeZone).Id") != "China Standard Time":
        raise Blocked("Windows timezone changed")
    if admin and not ctypes.windll.shell32.IsUserAnAdmin():
        raise Blocked("Elevated token required for MySQL service control")
    for key in ["mysql", "mysqlDefaults", "backupConfig", "backupScript", "verifyBackupScript",
                "localStop", "localStart", "age", "ageIdentity", "python", "docker", "boundedBackupScript"]:
        if not Path(c[key]).is_file():
            raise Blocked("Missing file: " + key)
    current = containers(c)
    unknown = [n for n, d in current.items() if d["running"] and n not in STOP]
    if unknown:
        raise Blocked("Unreviewed running containers: " + ",".join(unknown))
    if any(d["paused"] or d["restarting"] for d in current.values()):
        raise Blocked("Container is paused or restarting")
    validate_diagnostics(c, current)
    stop_signals = validate_stop_signals(c, current)
    task_state = tasks(c)
    if len(task_state) != len(c["tasks"]):
        raise Blocked("Expected scheduled task missing")
    if any(t["state"] == "Running" and t["name"] != "GYing Cloudflare Tunnel" for t in task_state):
        raise Blocked("Host publish/token task is running")
    if require_idle:
        assert_idle(c)
    if ps("(Get-Service -Name " + q(c["mysqlService"]) + ").Status.ToString()") != "Running":
        raise Blocked("MySQL baseline is not Running")
    if not healthy("http://127.0.0.1/api/movies/list?page=1&size=1"):
        raise Blocked("Website baseline unhealthy")
    cmd([c["python"], "-X", "utf8", c["backupScript"], "--config", c["backupConfig"]], 90)
    local = json.loads(local_command(c, "Stop", "-CheckOnly", "-ForReboot").splitlines()[-1])
    if local.get("checkOnly") is not True:
        raise Blocked("Local AI preflight did not return its read-only proof")
    if set(local.get("runningServices", [])) != set(local_running(c)):
        raise Blocked("Local AI listener/managed-service mismatch")
    authenticate_backup_identity(c)
    return {"at": now(), "boot": boot(), "containers": current, "tasks": task_state,
            "nativeServices": native_baseline(), "localServices": local.get("runningServices", []), "localInstances": local.get("instances", []), "staleRows": jobs(c), "stopSignals": stop_signals}

def same(left, right):
    return left["id"] == right["id"] and left["image"] == right["image"]


def state_path(c, value):
    path = Path(value).resolve(strict=True)
    root = Path(c["stateRoot"]).resolve(strict=True)
    if not path.is_relative_to(root) or path.name != "state.json":
        raise Blocked("Journal outside configured state root")
    return path

def validate_config(c):
    if set(c["tasks"]) != TASK_NAMES or len(c["tasks"]) != len(TASK_NAMES):
        raise Blocked("Only the reviewed host task names may be managed")
    if c["ignoredStaleRows"] != STALE_ROWS:
        raise Blocked("Stale row exceptions must match the two reviewed historical records exactly")
    if set(c.get("recoveryExcluded", {})) - {"gying-xunlei-path-probe-20261006"}:
        raise Blocked("Unreviewed recovery exclusion")
    if c.get("firstRun") != "2026-10-25T09:30:00+08:00":
        raise Blocked("Unexpected first maintenance time")
    port = c.get("backendHostPort", 8880)
    if type(port) is not int or not 1024 <= port <= 65535:
        raise Blocked("Invalid backendHostPort")
    if type(c.get("mysqlCrashRecovery", False)) is not bool:
        raise Blocked("mysqlCrashRecovery must be a boolean")
    if c.get("mysqlCrashRecovery") and c["mysqlService"] != "MySQL":
        raise Blocked("Only the reviewed MySQL service may receive crash recovery actions")

def validate_diagnostics(c, current):
    import hashlib
    name = "gying-xunlei-path-probe-20261006"
    item = current.get(name)
    if not item or not item["running"]:
        return
    excluded = c.get("recoveryExcluded", {}).get(name)
    if not excluded or not same(item, excluded) or item["restart"] != "no":
        raise Blocked("One-shot diagnostic requires its reviewed identity exclusion")
    command = docker(c, "inspect", "--format", "{{json .Config.Cmd}}", item["id"])
    if hashlib.sha256(command.encode()).hexdigest() != excluded["commandSha256"]:
        raise Blocked("Diagnostic command changed")
    docker(c, "exec", item["id"], "sh", "-c", DIAGNOSTIC_CHECK)

# The reviewed one-shot diagnostic has no application server. PID 1 is a shell
# waiting for exactly one 'tail -f /dev/null' child. Signal that child, keep files.
DIAGNOSTIC_CHECK = """set -eu
found=0
for entry in /proc/[0-9]*/stat; do
  line=$(cat "$entry" 2>/dev/null) || continue
  case "$line" in *" (tail) "*) ;; *) continue ;; esac
  rest=${line#*) }; set -- $rest
  [ "$2" = 1 ] || continue
  pid=${entry#/proc/}; pid=${pid%/stat}
  command=$(tr '\\000' ' ' < "/proc/$pid/cmdline")
  [ "$command" = 'tail -f /dev/null ' ] || exit 32
  found=$((found + 1)); target=$pid
done
[ "$found" = 1 ] || exit 33
"""
DIAGNOSTIC_STOP = DIAGNOSTIC_CHECK + 'kill -TERM "$target"\n'

def stop_worker(c, path):
    """Independent completion receipt outlives a crashed controller.
    No recovery in the same boot may start any container until this receipt proves
    Docker's blocking stop RPC finished, even if inspect already says stopped.
    """
    state = read(path)
    request = state["pendingStop"]
    receipt = path.parent / request["receipt"]
    original = state["baseline"]["containers"][request["name"]]
    result = {"requestId": request["requestId"], "containerId": original["id"],
              "boot": state["baseline"]["boot"], "phase": "dispatched"}
    save(receipt, result)
    try:
        if request["name"] in c.get("recoveryExcluded", {}):
            docker(c, "exec", original["id"], "sh", "-c", DIAGNOSTIC_STOP)
            deadline = time.monotonic() + c.get("stopSeconds", 180)
            while time.monotonic() < deadline:
                item = containers(c).get(request["name"])
                if not item or not same(item, original):
                    raise Blocked("Diagnostic identity changed")
                if not item["running"]:
                    break
                time.sleep(1)
            else:
                raise Blocked("Diagnostic graceful exit timed out")
        else:
            # Docker documents -1 as no SIGKILL deadline. Do not time out/kill
            # this client: a detached daemon RPC must finish before recovery.
            docker(c, "stop", "--timeout", "-1", original["id"], timeout=None)
        result.update(phase="completed", completedAt=now())
    except Exception as error:
        result.update(phase="failed", error=str(error) if isinstance(error, Blocked) else type(error).__name__)
    save(receipt, result)

def stop_settled(state, path):
    request = state.get("pendingStop")
    if not request:
        return True
    receipt = path.parent / request["receipt"]
    if not receipt.is_file():
        return False
    result = read(receipt)
    original = state["baseline"]["containers"][request["name"]]
    return (result.get("phase") == "completed" and
            result.get("requestId") == request["requestId"] and
            result.get("containerId") == original["id"] and
            result.get("boot") == state["baseline"]["boot"])

def stop(c, name, original, path):
    current = containers(c).get(name)
    if not current or not same(current, original):
        raise Blocked("Container identity changed: " + name)
    if not current["running"]:
        return
    request_id = uuid.uuid4().hex
    state = read(path)
    state["pendingStop"] = {"name": name, "requestId": request_id, "receipt": "stop-" + request_id + ".json"}
    save(path, state)
    subprocess.Popen([c["python"], "-X", "utf8", str(Path(__file__).resolve()),
                      "--config", state["config"], "--stop-worker", str(path)],
                     creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0), close_fds=True)
    deadline = time.monotonic() + c.get("stopSeconds", 180)
    while time.monotonic() < deadline:
        current = containers(c).get(name)
        if not current or not same(current, original):
            raise Blocked("Container identity changed during stop: " + name)
        state = read(path)
        if stop_settled(state, path) and not current["running"]:
            state.pop("pendingStop", None)
            state["stopped"].append(name)
            save(path, state)
            if current["exitCode"] in [137, 139]:
                raise Blocked("Unclean container exit: " + name)
            return
        time.sleep(2)
    raise Blocked("Graceful stop pending: " + name + "; no force kill or reboot; watchdog waits for completed receipt")

def wait_health(url, seconds=120):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if healthy(url):
            return True
        time.sleep(3)
    return False

def wait_container(c, name, original):
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        current = containers(c, name).get(name)
        if not current or not same(current, original):
            raise Blocked("Recovery refuses changed container: " + name)
        if current["running"] and not current["paused"] and not current["restarting"] and current["health"] in [None, "healthy"]:
            return
        time.sleep(3)
    raise Blocked("Container recovery health failed: " + name)

def verify_backup(c, directory):
    cmd([c["python"], "-X", "utf8", c["verifyBackupScript"], directory], timeout=None)
    root = Path(directory).resolve(strict=True)
    for entry in read(root / "manifest.json")["files"]:
        path = (root / entry["name"]).resolve(strict=True)
        if not path.is_relative_to(root) or path.suffix != ".age":
            raise Blocked("Unsafe backup artifact path")
        # Authenticate decryption without persisting or printing any plaintext.
        result = subprocess.run([c["age"], "-d", "-i", c["ageIdentity"], str(path)],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if result.returncode:
            raise Blocked("Backup decryption verification failed")

def retry_recovery(command):
    for delay in (5, 15, None):
        try:
            return command()
        except Blocked:
            if delay is None:
                raise
            time.sleep(delay)


def start_engine(c):
    try:
        cmd([c["docker"], "desktop", "start", "--timeout", "180"], 200)
    except Blocked:
        # Desktop may already be launching via Windows logon.
        pass
    retry_recovery(lambda: cmd([c["docker"], "info", "--format", "{{.ServerVersion}}"], 15))


def start_original(c, name, original):
    def start():
        current = containers(c, name).get(name)
        if not current or not same(current, original):
            # Identity mismatches never become permission to start another container.
            return False
        if not current["running"] and not current["restarting"]:
            docker(c, "start", original["id"], timeout=30)
        return True

    if not retry_recovery(start):
        raise Blocked("Recovery refuses changed container: " + name)
    wait_container(c, name, original)


def port_repair_parts(raw):
    """Hash-only comparison of create-time settings; never return them to logs."""
    if (not isinstance(raw, dict) or not isinstance(raw.get("Config"), dict)
            or not isinstance(raw.get("HostConfig"), dict)
            or not isinstance(raw["HostConfig"].get("PortBindings"), dict)
            or not isinstance(raw.get("Mounts"), list)
            or not isinstance(raw.get("NetworkSettings"), dict)
            or not isinstance(raw["NetworkSettings"].get("Networks"), dict)):
        raise Blocked("Invalid OpenClaw inspect settings")
    if (any(not isinstance(mount, dict) for mount in raw["Mounts"])
            or any(not isinstance(value, dict) or
                   (value.get("Aliases") is not None and
                    (not isinstance(value["Aliases"], list) or
                     any(not isinstance(alias, str) for alias in value["Aliases"])))
                   for value in raw["NetworkSettings"]["Networks"].values())):
        raise Blocked("Invalid OpenClaw inspect settings")
    config = dict(raw["Config"])
    config.pop("Image", None)  # The immutable image ID is checked separately.
    host = dict(raw["HostConfig"])
    host.pop("PortBindings", None)
    if "OomKillDisable" in host:
        if host["OomKillDisable"] is None:
            host["OomKillDisable"] = False
        elif type(host["OomKillDisable"]) is not bool:
            raise Blocked("Invalid OpenClaw OOM setting")
    mounts = [{key: mount.get(key) for key in
               ("Type", "Name", "Source", "Destination", "Mode", "RW", "Propagation")}
              for mount in raw.get("Mounts", [])]
    mounts.sort(key=lambda item: (str(item["Destination"]), str(item["Source"])))
    networks = {name: {"IPAMConfig": value.get("IPAMConfig"), "Links": value.get("Links"),
                      "Aliases": sorted(value.get("Aliases") or []), "DriverOpts": value.get("DriverOpts"),
                      "GwPriority": value.get("GwPriority")}
                for name, value in raw.get("NetworkSettings", {}).get("Networks", {}).items()}
    return {"config": config, "host": host, "mounts": mounts, "networks": networks}


def port_repair_hashes(raw):
    return {key: hashlib.sha256(json.dumps(value, ensure_ascii=False, sort_keys=True,
                                          separators=(",", ":")).encode("utf-8")).hexdigest()
            for key, value in port_repair_parts(raw).items()}


def openclaw_repair_container(c, state, original, new_boot):
    repair = state["openclawPortRepair"]
    if (not isinstance(repair, dict) or not isinstance(original, dict)
            or not isinstance(state.get("backup"), dict) or not isinstance(state.get("stopped"), list)):
        raise Blocked("Invalid OpenClaw port repair receipt")
    replacement = repair.get("replacementId", "")
    backup = state["backup"]
    expected_name = OPENCLAW + "-port-rollback-" + str(repair.get("originalId", ""))[:12]
    if (not new_boot or original.get("running") is not True or OPENCLAW not in state["stopped"]
            or repair.get("originalId") != original.get("id") or repair.get("image") != original.get("image")
            or repair.get("oldPort") != 3978 or repair.get("newPort") != 23978
            or repair.get("containerPort") != "3978/tcp" or repair.get("hostIp") != "127.0.0.1"
            or repair.get("rollbackName") != expected_name or repair.get("boot") != boot()
            or repair.get("resourceReadyValidated") is not True
            or not isinstance(repair.get("resourceReadySha256"), str)
            or not re.fullmatch(r"[0-9a-f]{64}", repair["resourceReadySha256"])
            or backup.get("status") != "complete"
            or backup.get("verified") != "SHA-256 and authenticated age decryption to null"
            or not isinstance(backup.get("directory"), str) or not backup["directory"].strip()
            or repair.get("backupDirectory") != backup.get("directory")
            or not isinstance(replacement, str) or not re.fullmatch(r"[0-9a-f]{64}", replacement)
            or replacement == original.get("id")):
        raise Blocked("Invalid OpenClaw port repair receipt")
    # The original stopped container remains available. Compare actual settings,
    # including credentials in memory, before allowing the replacement to start.
    def inspected(container_id):
        try:
            rows = json.loads(docker(c, "inspect", container_id))
            if not isinstance(rows, list) or len(rows) != 1 or not isinstance(rows[0], dict):
                raise ValueError()
            port_repair_parts(rows[0])
            if not isinstance(rows[0].get("State"), dict):
                raise ValueError()
            return rows[0]
        except (ValueError, TypeError, KeyError, IndexError):
            raise Blocked("Invalid OpenClaw inspect response") from None

    raw_old = inspected(original["id"])
    raw_new = inspected(replacement)
    bindings = json.loads(json.dumps(raw_old.get("HostConfig", {}).get("PortBindings", {})))
    if (raw_old.get("Id") != original["id"] or raw_new.get("Id") != replacement
            or raw_old.get("Image") != original["image"] or raw_new.get("Image") != original["image"]
            or raw_old["State"].get("Running") or raw_old["State"].get("Restarting")
            or raw_old["State"].get("Paused") or raw_old["State"].get("Status") not in {"created", "exited"}
            or raw_old.get("Name") != "/" + expected_name
            or raw_new.get("Name") != "/" + OPENCLAW
            or bindings.get("3978/tcp") != [{"HostIp": "127.0.0.1", "HostPort": "3978"}]):
        raise Blocked("OpenClaw port repair identity mismatch")
    bindings["3978/tcp"][0]["HostPort"] = "23978"
    if (raw_new.get("HostConfig", {}).get("PortBindings", {}) != bindings
            or port_repair_parts(raw_old) != port_repair_parts(raw_new)
            or repair.get("preservedHashes") != port_repair_hashes(raw_old)):
        raise Blocked("OpenClaw port repair parameter mismatch")
    return {**original, "id": replacement}


def recovery_container(c, state, name, new_boot):
    original = state["baseline"]["containers"].get(name)
    if name == OPENCLAW and "openclawPortRepair" in state:
        return openclaw_repair_container(c, state, original, new_boot)
    if name != BACKEND or "backendPortRepair" not in state:
        return original
    # Explicit operator receipt for a stopped backend recreated with the same
    # image and mounts after a host port conflict. The historical baseline stays intact.
    repair = state["backendPortRepair"]
    replacement = repair.get("replacementId", "")
    if (not new_boot or not original or not original["running"] or name not in state["stopped"]
            or repair.get("originalId") != original["id"] or repair.get("image") != original["image"]
            or repair.get("newPort") != c.get("backendHostPort", 8880) or repair.get("oldPort") == repair.get("newPort")
            or not isinstance(replacement, str) or not re.fullmatch(r"[0-9a-f]{64}", replacement)
            or replacement == original["id"]):
        raise Blocked("Invalid backend port repair receipt")
    return {**original, "id": replacement}


def mysql_status(c):
    return ps("(Get-Service -Name " + q(c["mysqlService"]) + ").Status.ToString()", 10)


def probe_database(c):
    result = cmd([c["mysql"], "--defaults-extra-file=" + c["mysqlDefaults"], "--connect-timeout=3",
                  "--batch", "--skip-column-names", "gying", "-e",
                  "SET SESSION TRANSACTION READ ONLY;START TRANSACTION READ ONLY;SELECT 1;ROLLBACK;"], 8)
    if result != "1":
        raise Blocked("Database read-only probe failed")


def recover(c, path):
    """Caller must hold the global lock. Failed recovery retains its journal for retry."""
    state = read(path)
    if state["phase"] in DONE:
        return
    new_boot = boot() != state["baseline"]["boot"]
    if not new_boot and not stop_settled(state, path):
        raise Blocked("Unsettled Docker stop RPC; recovery waits for its completion receipt")
    state["phase"] = "recovering"
    state["recoverySteps"] = decisions = {}
    state["health"] = {}
    state.pop("recoveredAt", None)
    if "recoveryError" in state:
        state["previousRecoveryError"] = state.pop("recoveryError")
    save(path, state)

    def step(key, action, *requires):
        missing = [dep for dep in requires if decisions.get(dep, {}).get("status") != "ok"]
        if missing:
            decisions[key] = {"status": "blocked", "requires": missing}
        else:
            decisions[key] = {"status": "running"}
            save(path, state)
            try:
                action()
                decisions[key] = {"status": "ok"}
            except Exception as error:
                decisions[key] = {"status": "failed", "error": str(error) if isinstance(error, Blocked) else type(error).__name__}
        save(path, state)

    def probe(url, seconds):
        state["health"][url] = wait_health(url, seconds)
        if not state["health"][url]:
            raise Blocked("HTTP health check failed: " + url)

    step("mysql", lambda: ps("Start-Service -Name " + q(c["mysqlService"]) + ";(Get-Service -Name " +
         q(c["mysqlService"]) + ").WaitForStatus('Running',[TimeSpan]::FromSeconds(90))", 100))
    step("docker", lambda: start_engine(c))
    baseline = state["baseline"]
    def restore_container(name):
        if name in c.get("recoveryExcluded", {}):
            return
        original = baseline["containers"].get(name)
        if not original or not original["running"]:
            return
        dependencies = ("mysql",) if name == BACKEND else ()
        step(name, lambda: start_original(c, name, recovery_container(c, state, name, new_boot)), "docker", *dependencies)

    for name in START:
        if name != OPENCLAW:
            restore_container(name)
    if BACKEND in decisions:
        step("backend-api", lambda: probe(f"http://127.0.0.1:{c.get('backendHostPort', 8880)}{MOVIE_LIST}", 180), BACKEND)
    if NGINX in decisions:
        def reload_nginx():
            cid = baseline["containers"][NGINX]["id"]
            docker(c, "exec", cid, "nginx", "-t")
            docker(c, "exec", cid, "nginx", "-s", "reload")
        step("nginx-config", reload_nginx, NGINX)
    origin_deps = tuple(key for key in ("backend-api", FRONTEND, "nginx-config") if key in decisions)
    step("local-ingress", lambda: (probe("http://127.0.0.1" + MOVIE_LIST, 180), probe("http://127.0.0.1/", 60)), *origin_deps)
    step("native-modes", lambda: restore_native_modes(state))
    for task in baseline["tasks"]:
        name = task["name"]
        if name not in TASK_NAMES:
            raise Blocked("Unreviewed recovery task")
        deps = () if not task["enabled"] else ("local-ingress",)
        if task["enabled"] and name == "GYing QQ Channel Auto Post" and "gying-movie-social-publisher-1" in decisions:
            deps += ("gying-movie-social-publisher-1",)
        step(name, lambda: ps(("Enable" if task["enabled"] else "Disable") +
             "-ScheduledTask -TaskName " + q(name) + "|Out-Null"), *deps)
    tunnel = any(t["name"] == TUNNEL and t["enabled"] and t["state"] == "Running" for t in baseline["tasks"])
    if tunnel:
        step("tunnel-start", lambda: ps("if((Get-ScheduledTask -TaskName 'GYing Cloudflare Tunnel').State -ne 'Running'){Start-ScheduledTask -TaskName 'GYing Cloudflare Tunnel'}"), TUNNEL)
    restore_container(OPENCLAW)
    for name in LOCAL:
        if name in baseline["localServices"]:
            step("local-ai:" + name, lambda: local_command(c, "Start", "-Service", name))
    for url in c["healthUrls"]:
        if url in state["health"]:
            continue
        is_tunnel_url = url.startswith(("https://", "http://127.0.0.1:20241/"))
        if tunnel or not is_tunnel_url:
            step("http:" + url, lambda: probe(url, 120), "tunnel-start" if is_tunnel_url else "local-ingress")
    failures = [key for key, value in decisions.items() if value["status"] == "failed"]
    if failures:
        raise Blocked("Recovery failed at: " + ", ".join(failures))
    state["recoveredAt"] = now()
    state["recoveryBoot"] = boot()
    state["phase"] = "recovered"
    state.pop("pendingStop", None)
    save(path, state)

def attempt_recovery(c, path):
    try:
        recover(c, path)
        return True
    except Exception as error:
        state = read(path)
        state["phase"] = "recovery_failed"
        state["recoveryError"] = str(error) if isinstance(error, Blocked) else type(error).__name__
        save(path, state)
        return False


def recovery_sample(c, state):
    failures = []
    status = "Unavailable"
    try:
        status = mysql_status(c)
        if status != "Running":
            raise Blocked("Database service is not running")
        probe_database(c)
    except Blocked:
        failures.append("mysql")
    try:
        current = containers(c)
        for name, original in state["baseline"]["containers"].items():
            if not original["running"] or name in c.get("recoveryExcluded", {}):
                continue
            expected = recovery_container(c, state, name, True)
            value = current.get(name)
            if (not value or not same(value, expected) or not value["running"] or value["paused"]
                    or value["restarting"] or value["health"] not in (None, "healthy")):
                failures.append(name)
    except Blocked:
        failures.append("docker-inspection")
    urls = list(dict.fromkeys([f"http://127.0.0.1:{c.get('backendHostPort', 8880)}{MOVIE_LIST}",
                              "http://127.0.0.1/", *c["healthUrls"]]))
    for url in urls:
        if not healthy(url):
            failures.append(url)
    return {"mysqlState": status, "failures": failures}


def observe_recovery(c, path, seconds=600, interval=20):
    """Observe after recovery; retry a late-stopped DB twice, never restart a live DB."""
    current_boot = boot()
    began = time.monotonic()
    stable_since = None
    failures_in_row = 0
    while True:
        with lock(c):
            state = read(path)
            # A newer maintenance owns its services. Never undo its intentional stop.
            if (boot() != current_boot or state.get("recoveryBoot") != current_boot
                    or state["phase"] != "recovered" or any(p != path for p in pending(c))):
                return
            record = state.setdefault("verification", {"boot": current_boot, "startedAt": now(),
                                                        "samples": 0, "repairs": 0})
            if record.get("phase") == "stable" and record.get("boot") == current_boot:
                return
            record.update(phase="observing", lastCheckedAt=now())
            sample = recovery_sample(c, state)
            record.update(lastSample=sample, samples=record["samples"] + 1)
            if sample["failures"]:
                stable_since = None
                failures_in_row += 1
            else:
                failures_in_row = 0
                if stable_since is None:
                    stable_since = time.monotonic()
            if failures_in_row >= 2:
                state["phase"] = "recovery_failed"
                state["recoveryError"] = "Post-recovery verification failed: " + ", ".join(sample["failures"])
                can_repair = sample["mysqlState"] == "Stopped" and record["repairs"] < 2
                record["phase"] = "repairing" if can_repair else "failed"
                if can_repair:
                    record["repairs"] += 1
                save(path, state)
                if not can_repair or not attempt_recovery(c, path):
                    raise Blocked("Post-recovery verification incomplete; inspect journal")
                stable_since = None
                failures_in_row = 0
            elif not sample["failures"] and time.monotonic() - stable_since >= seconds:
                record.update(phase="stable", completedAt=now(), continuousSeconds=seconds)
                save(path, state)
                return
            else:
                save(path, state)
            if time.monotonic() - began >= seconds * 3:
                state = read(path)
                state["verification"]["phase"] = "failed"
                state["phase"] = "recovery_failed"
                state["recoveryError"] = "Post-recovery observation exceeded its bounded window"
                save(path, state)
                raise Blocked("Post-recovery verification timed out")
        time.sleep(interval)


def recover_and_verify(c):
    with lock(c):
        targets = pending(c)
        for path in targets:
            state = read(path)
            if state.get("verification", {}).get("repairs", 0) >= 2:
                raise Blocked("Automatic database recovery limit reached; inspect journal")
            if not attempt_recovery(c, path):
                raise Blocked("Recovery incomplete; inspect maintenance journal")
        if not targets:
            # Repeated task starts may resume an interrupted observation, but never
            # reopen a historical journal or follow an earlier boot into a new one.
            current_boot = boot()
            candidates = []
            for path in Path(c["stateRoot"]).glob("*/state.json"):
                state = read(path)
                if state["phase"] == "recovered" and state.get("recoveryBoot") == current_boot:
                    candidates.append((state["recoveredAt"], path))
            if candidates:
                targets = [max(candidates)[1]]
    for path in targets:
        observe_recovery(c, path)
    # A custom/denied service-policy update must not prevent service restoration.
    if c.get("mysqlCrashRecovery", False):
        import runpy
        with lock(c):
            try:
                helper = runpy.run_path(str(Path(__file__).with_name("windows_service_recovery.py")))
                helper["ensure_policy"](Path(c["stateRoot"]) / "mysql-failure-actions.before.json")
            except Exception as error:
                raise Blocked("Service restoration completed; MySQL crash recovery policy needs review (" +
                              type(error).__name__ + ")") from None

def oneoff_permit(c, config, path):
    import hashlib
    root=(Path(c["stateRoot"])/"one-off").resolve()
    target=Path(path).resolve(strict=True)
    if target.parent!=root or target.suffix!=".json" or target.is_symlink():raise Blocked("One-off permit outside approved directory")
    permit=read(target)
    if set(permit)-{"version","id","host","configSha256","runtimeSha256","startAt","latestStartAt","finishBefore","createdAt","usedAt"}:raise Blocked("Unknown one-off permit field")
    if permit.get("version")!=1 or permit.get("host","").upper()!=c["host"].upper():raise Blocked("One-off host mismatch")
    if permit.get("configSha256")!=hashlib.sha256(Path(config).read_bytes()).hexdigest():raise Blocked("One-off configuration changed")
    if permit.get("runtimeSha256")!=hashlib.sha256(Path(__file__).read_bytes()).hexdigest():raise Blocked("One-off runtime changed")
    try:
        start,latest,finish=[dt.datetime.fromisoformat(permit[k]) for k in ["startAt","latestStartAt","finishBefore"]]
        if any(v.utcoffset()!=dt.timedelta(hours=8) for v in [start,latest,finish]):raise ValueError()
        if not dt.timedelta(0)<latest-start<=dt.timedelta(minutes=10) or not latest<finish<=start+dt.timedelta(minutes=60):raise ValueError()
    except (KeyError,TypeError,ValueError):raise Blocked("Invalid bounded one-off window")
    return permit,start,latest,finish

def maintenance_window(c, config, once, final=False):
    if once is None:return assert_window(final)
    permit,start,latest,finish=oneoff_permit(c,config,once)
    value=dt.datetime.now(dt.timezone.utc)
    if not start<=value<(finish if final else latest):raise Blocked("Outside explicit one-off window; no catch-up reboot")

def idle_preflight(c, config, once, attempt=None):
    """Wait for a natural idle gap before changing any service, within the original start window."""
    deadline=time.monotonic()+300
    while True:
        maintenance_window(c,config,once)
        try:
            return preflight(c,True)
        except BusyJobs as error:
            if time.monotonic()>=deadline:
                raise Blocked("No idle gap within five-minute preflight wait: "+str(error))
            if attempt:save(attempt,{**read(attempt),"stage":"waiting_idle","lastBusyReason":str(error)[:4000]})
            time.sleep(5)

def run(c, config, reboot, once=None, attempt=None):
    # Attempt logs are separate from state.json: no stopped services, no recovery obligation.
    attempt=Path(attempt) if attempt is not None else Path(c["stateRoot"])/"attempt-log"/(uuid.uuid4().hex+".json")
    attempt.parent.mkdir(parents=True,exist_ok=True)
    if once and not reboot:raise Blocked("One-off permit requires execute")
    record=read(attempt) if attempt.exists() else {}
    save(attempt,{**record,"startedAt":record.get("startedAt",now()),"mode":"one-off" if once else "weekly" if reboot else "rehearsal","stage":"window","status":"started"})
    try:
        _run(c,config,reboot,once,attempt)
        save(attempt,{**read(attempt),"finishedAt":now(),"status":"completed"})
    except Exception as error:
        save(attempt,{**read(attempt),"finishedAt":now(),"status":"failed","reason":str(error)[:4000] if isinstance(error,Blocked) else type(error).__name__})
        raise

def _run(c, config, reboot, once=None, attempt=None):
    if reboot:
        maintenance_window(c, config, once)
    if pending(c):
        raise Blocked("Previous maintenance needs recovery")
    if once:
        permit=read(once)
        if permit.get("usedAt"):raise Blocked("One-off maintenance permit already used")
        permit["usedAt"]=now();save(once,permit)
    if attempt:save(attempt,{**read(attempt),"stage":"preflight"})
    baseline = idle_preflight(c,config,once,attempt) if reboot else preflight(c,True)
    if reboot:
        maintenance_window(c, config, once)
    path = Path(c["stateRoot"]) / dt.datetime.now().strftime("%Y%m%d-%H%M%S") / "state.json"
    path.parent.mkdir(parents=True, exist_ok=False)
    state = {"phase": "prepared", "baseline": baseline, "stopped": [], "config": str(config)}
    save(path, state)
    if attempt:save(attempt,{**read(attempt),"stage":"maintenance","journal":str(path)})
    subprocess.Popen([c["python"], "-X", "utf8", str(Path(__file__).resolve()),
                      "--config", str(config), "--watch", str(path)],
                     creationflags=subprocess.CREATE_NO_WINDOW, close_fds=True)
    try:
        pause_dormant_native(state)
        for task in baseline["tasks"]:
            ps("Disable-ScheduledTask -TaskName " + q(task["name"]) + "|Out-Null")
        if any(t["state"] == "Running" and t["name"] != "GYing Cloudflare Tunnel" for t in tasks(c)):
            raise Blocked("Host job started during preflight")
        local_command(c, "Stop", "-Graceful", "-ForReboot")
        state = read(path)
        state["phase"] = "stopping"
        save(path, state)
        for name in STOP:
            original = baseline["containers"].get(name)
            if not original or not original["running"]:
                continue
            if name in ["gying-movie-backend-1", "gying-movie-social-publisher-1", "gying-movie-gying-source-1"]:
                assert_idle(c)
            stop(c, name, original, path)
        # Check again after writers exit. Never reboot with a newly stranded RUNNING row.
        assert_idle(c)
        state = read(path)
        state["phase"] = "backup"
        save(path, state)
        out = cmd([c["python"], "-X", "utf8", c["boundedBackupScript"], "--config", str(config),
                   "--folder", str(path.parent / "backup-job")], timeout=1050)
        backup = json.loads(out.splitlines()[-1])
        if backup.get("status") != "complete":
            raise Blocked("Backup incomplete")
        if not backup.get("verifiedArtifacts") or backup.get("verified") != "SHA-256 and authenticated age decryption to null":
            raise Blocked("Authenticated backup verification receipt missing")
        state["backup"] = backup
        state["backup"]["verified"] = "SHA-256 and authenticated age decryption to null"
        save(path, state)
        if reboot:
            maintenance_window(c, config, once, final=True)
        ps("Stop-Service -Name " + q(c["mysqlService"]) + ";(Get-Service -Name " + q(c["mysqlService"]) +
           ").WaitForStatus('Stopped',[TimeSpan]::FromSeconds(120))", 135)
        if any(d["running"] for d in containers(c).values()):
            raise Blocked("A container started during maintenance; no Docker Desktop shutdown")
        cmd([c["docker"], "desktop", "stop", "--timeout", "120"], 140)
        state["phase"] = "awaiting_reboot" if reboot else "rehearsal_complete"
        state["shutdownIssuedAt"] = now()
        save(path, state)
        if reboot:
            maintenance_window(c, config, once, final=True)
            # Microsoft: nonzero /t implies /f. Zero timeout preserves application vetoes.
            cmd(["shutdown.exe", "/r", "/t", "0", "/d", "p:0:0",
                 "/c", "Weekly graceful maintenance; login to restore GYING services"])
        else:
            recover(c, path)
    except Exception as error:
        state = read(path)
        state["phase"] = "aborted"
        state["error"] = str(error) if isinstance(error, Blocked) else type(error).__name__
        save(path, state)
        attempt_recovery(c, path)
        raise
    print(json.dumps({"attempt": str(path.parent), "phase": read(path)["phase"]}))

def watch(c, path):
    for _ in range(720):
        state = read(path)
        if state["phase"] in DONE or boot() != state["baseline"]["boot"]:
            return
        if state["phase"] == "awaiting_reboot":
            elapsed = (dt.datetime.now(dt.timezone.utc) - dt.datetime.fromisoformat(state["shutdownIssuedAt"])).total_seconds()
            if elapsed < 180:
                time.sleep(10)
                continue
        try:
            with lock(c):
                # Main process released/crashed. Only one actor may restore services.
                if state.get("shutdownIssuedAt"):
                    cmd(["shutdown.exe", "/a"], check=False)
                if attempt_recovery(c, path):
                    return
        except Blocked:
            pass
        time.sleep(10)

def run_locked(c, config, reboot, once=None):
    """Record startup before locking; only a busy maintenance lock may briefly wait."""
    attempt = Path(c["stateRoot"]) / "attempt-log" / (uuid.uuid4().hex + ".json")
    attempt.parent.mkdir(parents=True, exist_ok=True)
    save(attempt, {"startedAt": now(), "mode": "one-off" if once else "weekly" if reboot else "rehearsal",
                   "stage": "lock", "status": "started"})
    deadline = time.monotonic() + 30
    try:
        if once:
            target = Path(once).resolve()
            approved = (Path(c["stateRoot"]) / "one-off").resolve()
            if target.parent == approved and target.suffix == ".json" and not Path(once).is_symlink():
                save(attempt, {**read(attempt), "onceWindow": str(target)})
        while True:
            if reboot:
                maintenance_window(c, config, once)
            try:
                manager = lock(c)
                manager.__enter__()
            except Blocked as error:
                remaining = deadline - time.monotonic()
                if str(error) != "Another maintenance/recovery process owns the lock" or remaining <= 0:
                    raise
                save(attempt, {**read(attempt), "stage": "waiting_lock", "lastLockReason": str(error)})
                time.sleep(min(1, remaining))
                continue
            try:
                return run(c, config, reboot, once, attempt=attempt)
            finally:
                manager.__exit__(None, None, None)
    except Exception as error:
        record = read(attempt)
        record.update(finishedAt=now(), status="failed",
                      reason=str(error)[:4000] if isinstance(error, Blocked) else type(error).__name__)
        if isinstance(error, OSError):
            record["errorCode"] = {key: getattr(error, key, None) for key in ("errno", "winerror")}
        save(attempt, record)
        raise


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--config", required=True)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--readiness", action="store_true")
    modes.add_argument("--execute", action="store_true")
    modes.add_argument("--rehearse", action="store_true")
    modes.add_argument("--recover", action="store_true")
    modes.add_argument("--watch")
    modes.add_argument("--stop-worker")
    parser.add_argument("--once-window",help="Reviewed one-off permit under stateRoot/one-off; requires --execute")
    args = parser.parse_args()
    if args.once_window and not args.execute:parser.error("--once-window requires --execute")
    config = Path(args.config).resolve(strict=True)
    c = read(config)
    validate_config(c)
    if os.environ.get("COMPUTERNAME", "").upper() != c["host"].upper():
        raise Blocked("Maintenance configured for a different host")
    if args.stop_worker:
        stop_worker(c, state_path(c, args.stop_worker))
    elif args.watch:
        watch(c, state_path(c, args.watch))
    elif args.recover:
        recover_and_verify(c)
        print("Recovery check complete")
    elif args.execute or args.rehearse:
        run_locked(c, config, args.execute, args.once_window)
    else:
        report = preflight(c, require_idle=not args.readiness)
        print(json.dumps({"mode": "read-only", "at": report["at"],
              "busyJobs": active(jobs(c), c["ignoredStaleRows"]), "activeContainers": sum(d["running"] for d in report["containers"].values()),
              "localServices": report["localServices"], "pendingAttempts": len(pending(c)),
              "schedule": "Sunday 09:30 Asia/Shanghai", "recovery": "after ASUS interactive logon"}))

if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print("Maintenance stopped: " + (str(error) if isinstance(error, Blocked) else type(error).__name__), file=sys.stderr)
        sys.exit(1)
