import argparse
from bisect import bisect_left
import collections
import datetime
import hashlib
import http.client
import json
import os
import re
import stat
import subprocess
from pathlib import Path


EXCLUDED = {"node_modules", "target", "dist", "bin", "obj", ".git", ".next", "private", "secrets",
            "extracted", "standalone", "static", "public", "backend-image", "frontend-image",
            "data", "logs", "local-career", "personal", "accounts", "cookies", "sessions", "credentials"}
REFERENCE_SUFFIXES = {".json", ".py", ".ps1", ".md", ".yaml", ".yml", ".xml"}
RECOVERY_TAG = re.compile(r"rollback|recovery|rescue|backup", re.IGNORECASE)
KNOWN_BASES = {"maven", "mysql", "node", "python", "eclipse-temurin", "alpine", "busybox", "nginx"}
HEX_RUN = re.compile(r"[0-9a-fA-F]{8,}")
CONTAINER_FORMAT = ('{"id":{{json .Id}},"name":{{json .Name}},"image":{{json .Image}},"state":{{json .State.Status}},'
                    '"startedAt":{{json .State.StartedAt}},"configFiles":{{with .Config.Labels}}'
                    '{{json (index . "com.docker.compose.project.config_files")}}{{else}}null{{end}}}')


def run(command, timeout=60):
    return subprocess.run(command, capture_output=True, text=True, encoding="utf-8", timeout=timeout)


def output(command):
    result = run(command)
    if result.returncode:
        raise RuntimeError("Read-only command failed: " + " ".join(command[:3]))
    return result.stdout


class PipeSocket:
    def __init__(self, stream):
        self.stream = stream

    def makefile(self, *args, **kwargs):
        return self.stream


def image_usage():
    endpoint = json.loads(output(["docker", "context", "inspect", "--format", "{{json .Endpoints.docker.Host}}"] ))
    if not endpoint.startswith("npipe:////./pipe/"):
        return {"available": False, "reason": "Image-only usage probe currently supports local Windows named-pipe contexts"}
    version = json.loads(output(["docker", "version", "--format", "{{json .Server.APIVersion}}"] ))
    pipe = chr(92) * 2 + "." + chr(92) + "pipe" + chr(92) + endpoint.rsplit("/", 1)[1]
    with open(pipe, "r+b", buffering=0) as stream:
        stream.write(("GET /v" + version + "/system/df?type=image HTTP/1.1\r\nHost: docker\r\nConnection: close\r\n\r\n").encode("ascii"))
        response = http.client.HTTPResponse(PipeSocket(stream))
        response.begin()
        document = json.loads(response.read())
        if response.status != 200:
            return {"available": False, "status": response.status}
    return {"available": True, "imageLayerBytes": document.get("LayersSize"),
            "images": [{key: image.get(key) for key in ["Id", "Size", "SharedSize", "Containers"]}
                       for image in document.get("Images") or []]}


def build_cache_partitions():
    partitions = []
    for cache_type in ("source.local", "source.git.checkout", "exec.cachemount", "regular"):
        observed = run(["docker", "buildx", "du", "--format", "json", "--filter", "type=" + cache_type], timeout=45)
        partition = {"type": cache_type, "available": observed.returncode == 0}
        if observed.returncode:
            missing = re.search(r"/snapshots/([0-9]+)/fs", observed.stderr)
            cache_record = re.search(r"usage for ([a-z0-9]+)", observed.stderr)
            partition.update({"missingSnapshot": missing.group(1) if missing else None,
                              "failedCacheRecord": cache_record.group(1) if cache_record else None})
        else:
            records = [json.loads(line) for line in observed.stdout.splitlines() if line.strip()]
            partition["records"] = [{key: record.get(key) for key in ["ID", "Size", "Type", "Shared", "Reclaimable", "Parents", "LastUsedAt"]}
                                    for record in records]
            partition["recordCount"] = len(records)
            total = 0
            for record in records:
                match = re.fullmatch(r"([0-9.]+)\s*(B|kB|MB|GB|TB)", record["Size"])
                if match is None:
                    raise ValueError("Unsupported BuildKit size display")
                total += int(float(match.group(1)) * {"B": 1, "kB": 1000, "MB": 1000000, "GB": 1000000000, "TB": 1000000000000}[match.group(2)])
            partition["displaySizeBytesEstimate"] = total
        partitions.append(partition)
    return {"partitions": partitions, "netReclaimableBytes": None,
            "limitations": ["Partition sizes are estimates parsed from rounded BuildKit display values, not physical reclaim measurements.",
                            "Cache records may share data with images or other records; do not add partition totals to image totals.",
                            "A failed regular partition still prevents complete cache accounting; no deletion is authorized."]}


def safe_info(path, reference=False, maximum_bytes=None, allow_inventory=False):
    if any(part.lower() in EXCLUDED for part in path.parts) or path.name.lower().startswith(".env"):
        return None
    if reference and (path.suffix.lower() not in REFERENCE_SUFFIXES or path.name.lower().startswith("m1-") and not allow_inventory):
        return None
    try:
        for parent in reversed(path.parents):
            info = parent.lstat()
            if (not stat.S_ISDIR(info.st_mode) or stat.S_ISLNK(info.st_mode)
                    or getattr(info, "st_file_attributes", 0) & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400)):
                return None
        info = path.lstat()
        if (stat.S_ISLNK(info.st_mode) or getattr(info, "st_file_attributes", 0) & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400)
                or maximum_bytes is not None and info.st_size > maximum_bytes):
            return None
        return info
    except OSError:
        return None


def safe_reference(path, maximum_bytes=2_000_000, allow_inventory=False):
    info = safe_info(path, reference=True, maximum_bytes=maximum_bytes, allow_inventory=allow_inventory)
    return info is not None and stat.S_ISREG(info.st_mode)


def archive_digest(path):
    info = safe_info(path)
    if info is None or not stat.S_ISREG(info.st_mode):
        raise ValueError("Archive must be a safe regular file without links or sensitive parents")
    descriptor = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
                         | getattr(os, "O_BINARY", 0) | getattr(os, "O_NONBLOCK", 0))
    digest = hashlib.sha256()
    with os.fdopen(descriptor, "rb") as stream:
        before = os.fstat(stream.fileno())
        if not stat.S_ISREG(before.st_mode):
            raise ValueError("Archive changed before hashing")
        while chunk := stream.read(1024 * 1024):
            digest.update(chunk)
        after = os.fstat(stream.fileno())
    if (before.st_ino, before.st_size, before.st_mtime_ns) != (after.st_ino, after.st_size, after.st_mtime_ns):
        raise ValueError("Archive changed while hashing")
    return digest.hexdigest()


def previous_protection(path):
    if path is None:
        return {"images": set(), "archives": set(), "archivePaths": set(), "sha256": None}
    if not safe_reference(path, maximum_bytes=32 * 1024 ** 2, allow_inventory=True):
        raise ValueError("Previous inventory must be a bounded safe regular JSON file")
    contents = path.read_bytes()
    report = json.loads(contents)
    images, archives, archive_paths = set(), set(), set()
    for name, key, selected, pattern in (("images", "id", images, r"sha256:[0-9a-f]{64}"),
                                         ("agentArchives", "sha256", archives, r"[0-9a-f]{64}")):
        if not isinstance(report.get(name), list):
            raise ValueError("Previous protection inventory is incomplete")
        for row in report[name]:
            if (not isinstance(row, dict) or not isinstance(row.get(key), str) or not re.fullmatch(pattern, row[key])
                    or row.get("classification") not in ("protected", "review-candidate")):
                raise ValueError("Previous protection entry differs from the inventory schema")
            if row["classification"] == "protected":
                selected.add(row[key])
                if name == "agentArchives":
                    if not isinstance(row.get("path"), str) or not row["path"]:
                        raise ValueError("Previously protected archive paths must be recorded")
                    archive_paths.add(row["path"].replace(chr(92), "/").casefold())
    return {"images": images, "archives": archives, "archivePaths": archive_paths, "sha256": hashlib.sha256(contents).hexdigest()}


class ImageReferences:
    def __init__(self, images):
        self.identifiers = sorted(images)
        self.tags = collections.defaultdict(list)
        for identifier, image in images.items():
            for tag in image["tags"]:
                self.tags[tag[:8]].append((tag, identifier))

    def matches(self, text):
        matched = set()
        for run in HEX_RUN.finditer(text):
            if run.end() - run.start() > 64:
                continue
            prefix = "sha256:" + run.group().lower()
            index = bisect_left(self.identifiers, prefix)
            while index < len(self.identifiers) and self.identifiers[index].startswith(prefix):
                matched.add(self.identifiers[index])
                index += 1
        for prefix, entries in self.tags.items():
            if prefix in text:
                matched.update(identifier for tag, identifier in entries if tag in text)
        return matched


def container_snapshot():
    identifiers = sorted(output(["docker", "ps", "-aq", "--no-trunc"]).splitlines())
    rows = []
    for offset in range(0, len(identifiers), 40):
        batch = identifiers[offset:offset + 40]
        raw = output(["docker", "inspect", "--type", "container", "--format", CONTAINER_FORMAT, *batch])
        rows.extend(json.loads(line) for line in raw.splitlines())
    rows.sort(key=lambda row: row["id"])
    if [row["id"] for row in rows] != identifiers:
        raise RuntimeError("Docker returned an inconsistent container snapshot")
    return rows


def reference_paths(repo, agent, releases):
    paths = set()
    for root in (repo, agent):
        tracked = output(["git", "-C", str(root), "ls-files", "--", "docs", "docker-compose.prod.yml", "Dockerfile"])
        paths.update(root / name for name in tracked.splitlines())
    discovered = output(["rg", "--files", "--glob-case-insensitive", str(releases), "-g", "*.json", "-g", "*.py", "-g", "*.ps1", "-g", "*.md",
                         "-g", "*.yaml", "-g", "*.yml", "-g", "*.xml", *sum((["-g", "!" + name] for name in EXCLUDED), [])])
    paths.update(Path(name) for name in discovered.splitlines())
    return sorted(path for path in paths if safe_reference(path))


def collect(args):
    repo = Path(output(["git", "rev-parse", "--show-toplevel"]).strip()).resolve(strict=True)
    agent = args.agent_root.absolute()
    releases = args.release_root.absolute()
    for directory in (agent, releases):
        info = safe_info(directory)
        if info is None or not stat.S_ISDIR(info.st_mode):
            raise ValueError("Inventory roots must be safe non-linked directories")
    prior = previous_protection(getattr(args, "previous_inventory", None))
    image_ids = sorted(set(output(["docker", "image", "ls", "-aq", "--no-trunc"]).splitlines()))
    images = {}
    for offset in range(0, len(image_ids), 40):
        for image in json.loads(output(["docker", "image", "inspect", *image_ids[offset:offset + 40]])):
            images[image["Id"]] = {
                "id": image["Id"], "tags": image.get("RepoTags") or [], "created": image["Created"],
                "inspectSizeBytes": image["Size"], "layers": image.get("RootFS", {}).get("Layers", []),
                "containers": [], "protection": [], "referencePaths": [],
            }
    containers = []
    config_paths = set()
    initial_containers = container_snapshot()
    for container in initial_containers:
        name = container["name"].lstrip("/")
        if container["image"] not in images:
            raise RuntimeError("Docker image set changed during the read-only inventory")
        containers.append({"id": container["id"], "name": name, "image": container["image"], "state": container["state"]})
        images[container["image"]]["containers"].append(name)
        config_paths.update(Path(path) for path in (container["configFiles"] or "").split(",") if path)
    paths = set(reference_paths(repo, agent, releases)) | {path for path in config_paths if safe_reference(path)}
    runtime = agent / ".local/runtime/backend"
    runtime_info = safe_info(runtime)
    record_path = agent / ".local/backend.pid.json"
    if runtime_info is None or not stat.S_ISDIR(runtime_info.st_mode) or not safe_reference(record_path):
        raise ValueError("Agent runtime and identity must stay within safe non-linked paths")
    record = json.loads(record_path.read_text(encoding="utf-8-sig"))
    ready_path = Path(record["controlDirectory"]) / "identity.json"
    if not safe_reference(ready_path):
        raise ValueError("Agent control identity must be a bounded safe regular file")
    ready = json.loads(ready_path.read_text(encoding="utf-8-sig"))
    live_jar_hash = None
    jars = []
    for directory in sorted(runtime.iterdir()):
        info = safe_info(directory)
        if info is None or not stat.S_ISDIR(info.st_mode):
            continue
        path = directory / "local-ai-agent.jar"
        info = safe_info(path)
        if info is None or not stat.S_ISREG(info.st_mode):
            continue
        digest = archive_digest(path)
        jars.append({"path": str(path), "sizeBytes": path.stat().st_size, "sha256": digest,
                     "directoryHashMatches": path.parent.name == digest, "referencePaths": [], "protection": []})
    references = ImageReferences(images)
    for path in sorted(paths):
        try:
            text = path.read_text(encoding="utf-8-sig")
        except (UnicodeError, OSError):
            continue
        for identifier in references.matches(text):
            images[identifier]["referencePaths"].append(str(path))
        for jar in jars:
            if jar["sha256"] in text or Path(jar["path"]).parent.name in text:
                jar["referencePaths"].append(str(path))
        if path.name == "deployment-result.json":
            try:
                receipt = json.loads(text)
                if (receipt.get("status") == "deployed" and receipt.get("processId") == record.get("processId")
                        and receipt.get("instanceId") == record.get("instanceId")):
                    live_jar_hash = receipt.get("runtimeSha256")
            except (ValueError, AttributeError):
                pass
    layer_owners = collections.defaultdict(list)
    for image in images.values():
        for layer in image["layers"]:
            layer_owners[layer].append(image["id"])
        if image["containers"]:
            image["protection"].append("Referenced by an existing running or stopped container")
        if any(RECOVERY_TAG.search(tag) for tag in image["tags"]):
            image["protection"].append("Recovery-labelled tag retained")
        if any(tag.rsplit(":", 1)[0] in KNOWN_BASES for tag in image["tags"]):
            image["protection"].append("Build, test or operational base image retained")
        if image["referencePaths"]:
            image["protection"].append("Referenced by versioned manuals or retained release files")
        if image["id"] in prior["images"]:
            image["protection"].append("Previously protected image retained despite new exclusions or missing references")
        image["classification"] = "protected" if image["protection"] else "review-candidate"
    candidates = {image["id"] for image in images.values() if image["classification"] == "review-candidate"}
    for image in images.values():
        image["layerCount"] = len(image["layers"])
        image["layersSharedWithProtectedImages"] = sum(any(owner not in candidates for owner in layer_owners[layer])
                                                        for layer in image["layers"])
        image["exclusiveLayersInCandidateSet"] = sum(all(owner in candidates for owner in layer_owners[layer])
                                                    for layer in image["layers"])
    for jar in jars:
        if jar["sha256"] == live_jar_hash:
            jar["protection"].append("Accepted deployment matches the recorded live instance; mutations still require managed preflight")
        if jar["referencePaths"]:
            jar["protection"].append("Referenced by retained release/recovery evidence")
        prior_path = jar["path"].replace(chr(92), "/").casefold() in prior["archivePaths"]
        if jar["sha256"] in prior["archives"] or prior_path:
            jar["protection"].append("Previously protected archive retained despite new exclusions or missing references")
        jar["previousProtectedDigestChanged"] = prior_path and jar["sha256"] not in prior["archives"]
        jar["classification"] = "protected" if jar["protection"] else "review-candidate"
    size_rows = [json.loads(line) for line in output(["docker", "image", "ls", "--format", "json"]).splitlines() if line]
    for image in images.values():
        image["dockerListSize"] = next((row["Size"] for row in size_rows if image["id"].split(":")[1].startswith(row["ID"])), None)
    cache_result = run(["docker", "system", "df", "-v", "--format", "json"], timeout=120)
    cache_status = {"available": cache_result.returncode == 0, "exit": cache_result.returncode}
    if cache_result.returncode:
        cache_status["reason"] = "Docker daemon cannot resolve a retained build-cache snapshot; net reclaimable bytes unavailable"
    else:
        cache_status["data"] = json.loads(cache_result.stdout)
    try:
        usage = image_usage()
    except (OSError, RuntimeError, ValueError, http.client.HTTPException):
        usage = {"available": False, "reason": "Image-only usage probe failed; keep logical sizes separate"}
    image_sizes = {image["Id"]: image for image in usage.get("images", [])}
    for image in images.values():
        observed = image_sizes.get(image["id"], {})
        image["engineImageBytes"] = observed.get("Size")
        image["engineSharedBytes"] = observed.get("SharedSize")
    partitions = build_cache_partitions()
    current_images = sorted(set(output(["docker", "image", "ls", "-aq", "--no-trunc"]).splitlines()))
    if current_images != image_ids:
        raise RuntimeError("Docker inventory changed; no stable candidate list can be produced")
    for offset in range(0, len(current_images), 40):
        current = json.loads(output(["docker", "image", "inspect", *current_images[offset:offset + 40]]))
        for image in current:
            captured = images[image["Id"]]
            if (sorted(image.get("RepoTags") or []) != sorted(captured["tags"])
                    or image.get("RootFS", {}).get("Layers", []) != captured["layers"]):
                raise RuntimeError("Docker tags or layers changed during inventory")
    if container_snapshot() != initial_containers:
        raise RuntimeError("Docker container identity, configuration or state changed during inventory")
    if not safe_reference(record_path):
        raise ValueError("Agent identity path became unsafe during inventory")
    current_record = json.loads(record_path.read_text(encoding="utf-8-sig"))
    if any(current_record.get(key) != record.get(key) for key in ("processId", "startedAt", "instanceId", "controlDirectory")):
        raise RuntimeError("Recorded Agent identity changed during inventory")
    candidate_sizes_known = all(identifier in image_sizes and type(image_sizes[identifier].get("Size")) is int
                                and type(image_sizes[identifier].get("SharedSize")) is int
                                and 0 <= image_sizes[identifier]["SharedSize"] <= image_sizes[identifier]["Size"]
                                for identifier in candidates)
    vhdx = args.vhdx.resolve(strict=True) if args.vhdx else None
    return {
        "observedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(), "mode": "read-only inventory; no deletion authorized",
        "sourceCommit": output(["git", "rev-parse", "HEAD"]).strip(), "referenceFilesScanned": len(paths),
        "toolSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "previousInventorySha256": prior["sha256"], "referenceExclusions": sorted(EXCLUDED),
        "containers": containers, "images": list(images.values()), "agentArchives": jars,
        "agentRecordedIdentity": {key: record.get(key) for key in ["processId", "startedAt", "instanceId"]},
        "agentReadyIdentityMatches": all(record.get(key) is not None and record.get(key) == ready.get(key)
                                         for key in ["processId", "startedAt", "instanceId"]),
        "cacheUsage": cache_status, "buildCachePartitions": partitions,
        "imageOnlyUsage": usage, "netReclaimableBytes": None,
        "vhdx": {"path": str(vhdx), "fileLengthBytes": vhdx.stat().st_size} if vhdx else None,
        "summary": {"imageCount": len(images), "protectedImages": len(images) - len(candidates), "reviewCandidateImages": len(candidates),
                    "imageInspectBytesLogicalSum": sum(image["inspectSizeBytes"] for image in images.values()),
                    "candidateInspectBytesLogicalSum": sum(images[identifier]["inspectSizeBytes"] for identifier in candidates),
                    "candidateUniqueImageBytesEngineView": sum(image_sizes[identifier]["Size"] - image_sizes[identifier]["SharedSize"]
                                                               for identifier in candidates) if candidate_sizes_known else None,
                    "candidateImageUsageComplete": candidate_sizes_known,
                    "agentArchiveCount": len(jars), "agentArchiveBytes": sum(item["sizeBytes"] for item in jars)},
        "limitations": ["Image inspect sizes and Docker list disk usage are different containerd views and are not additive physical storage.",
                        "Shared layers and build cache prevent converting logical image totals into net reclaimable bytes.",
                        "VHDX file length is neither live data size nor reclaimable physical disk space.",
                        "Absence from scanned references is not proof that an image or archive is unused.",
                        "Sensitive data, logs, personal materials and linked paths are excluded; previous protections are not automatically demoted.",
                        "Recorded Agent identity equality does not independently prove the live OS process or loaded archive.",
                        "All review candidates require per-object review, authorization and a fresh reference check before deletion."],
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--agent-root", type=Path, required=True)
    parser.add_argument("--release-root", type=Path, required=True)
    parser.add_argument("--vhdx", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--previous-inventory", type=Path)
    args = parser.parse_args()
    if args.output.exists():
        raise FileExistsError("Choose a new inventory output")
    report = collect(args)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"output": str(args.output.resolve()), "summary": report["summary"],
                      "netReclaimableBytes": report["netReclaimableBytes"], "cacheUsageAvailable": report["cacheUsage"]["available"]}))
