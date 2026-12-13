"""Validate complete empty-engine evidence without changing old receipts or starting an engine."""
import json
import re


NAMESPACES = ("mnt", "pid", "net", "ipc", "uts", "cgroup")
NAMESPACE = re.compile(r"(?:mnt|pid|net|ipc|uts|cgroup):\[[0-9]+\]")


def unique_pairs(pairs):
    result = {}
    for name, value in pairs:
        if name in result:
            raise ValueError("Duplicate receipt key")
        result[name] = value
    return result


def decode(content):
    if len(content) > 65536:
        raise ValueError("Receipt byte budget exceeded")
    return json.loads(content, object_pairs_hook=unique_pairs)


def validate(before, inside, info, counters, cleanup, producer_id, run_id, server_version):
    if not re.fullmatch(r"[a-f0-9]{32}", run_id):
        raise ValueError("Invalid fixture identity")
    for name in NAMESPACES:
        if (not isinstance(before.get(name), str) or not isinstance(inside.get(name), str)
                or not NAMESPACE.fullmatch(before[name]) or not NAMESPACE.fullmatch(inside[name])
                or not before[name].startswith(name + ":") or not inside[name].startswith(name + ":")
                or before[name] == inside[name]):
            raise ValueError("Missing, invalid, or shared namespace evidence")
    if (type(inside.get("processId")) is not int or inside["processId"] != 1
            or type(inside.get("memoryMax")) is not int or inside["memoryMax"] != 384 * 1024 ** 2
            or type(inside.get("swapMax")) is not int or inside["swapMax"] != 0
            or inside.get("cpuMax") != "50000 100000"):
        raise ValueError("Process or enforced resource limits differ")
    if (type(inside.get("fsBlockSize")) is not int or type(inside.get("fsBlockCount")) is not int
            or inside["fsBlockSize"] <= 0 or inside["fsBlockCount"] <= 0
            or not 0 < inside["fsBlockSize"] * inside["fsBlockCount"] <= 6 * 1024 ** 3):
        raise ValueError("Filesystem capacity is not within its hard bound")
    if (not isinstance(info.get("id"), str) or not info["id"] or info["id"] == producer_id
            or info.get("name") != "gying-m1-" + run_id[:8] or info.get("root") != "/tmp/store/docker"
            or info.get("driver") != "overlayfs" or info.get("cgroupDriver") != "cgroupfs"
            or info.get("cgroupVersion") != "2" or type(info.get("images")) is not int
            or type(info.get("containers")) is not int or info["images"] != 0 or info["containers"] != 0
            or not isinstance(server_version, str) or not server_version or info.get("serverVersion") != server_version):
        raise ValueError("API does not identify the isolated empty engine")
    if (type(counters.get("memoryPeakBytes")) is not int or not 0 < counters["memoryPeakBytes"] <= 384 * 1024 ** 2
            or any(type(counters.get(name)) is not int or counters[name] != 0 for name in ("oom", "oom_kill"))):
        raise ValueError("Missing or failed peak and OOM counters")
    for name in ("cgroupRemoved", "loopDetached", "nativeTemporaryDirectoryRemoved", "temporaryDiskRemoved", "productionUnchanged"):
        if cleanup.get(name) is not True:
            raise ValueError("Incomplete cleanup or production identity proof")
    return {"completeEmptyEngineReceiptPassed": True, "imageRestoreProven": False, "deletionAuthorized": False}
