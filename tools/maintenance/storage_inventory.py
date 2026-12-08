import argparse
import collections
import datetime
import hashlib
import http.client
import json
import re
import subprocess
from pathlib import Path


EXCLUDED = {"node_modules", "target", "dist", "bin", "obj", ".git", ".next", "private", "secrets",
            "extracted", "standalone", "static", "public", "backend-image", "frontend-image"}
REFERENCE_SUFFIXES = {".json", ".py", ".ps1", ".md", ".yaml", ".yml", ".xml"}
RECOVERY_TAG = re.compile(r"rollback|recovery|rescue|backup", re.IGNORECASE)
KNOWN_BASES = {"maven", "mysql", "node", "python", "eclipse-temurin", "alpine", "busybox", "nginx"}
HEX_ID = re.compile(r"(?<![0-9a-f])[0-9a-f]{8,64}(?![0-9a-f])", re.IGNORECASE)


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


def reference_paths(repo, agent, releases):
    paths = set()
    for root in (repo, agent):
        tracked = output(["git", "-C", str(root), "ls-files", "--", "docs", "docker-compose.prod.yml", "Dockerfile"])
        paths.update(root / name for name in tracked.splitlines())
    discovered = output(["rg", "--files", str(releases), "-g", "*.json", "-g", "*.py", "-g", "*.ps1", "-g", "*.md",
                         "-g", "*.yaml", "-g", "*.yml", "-g", "*.xml", *sum((["-g", "!" + name] for name in EXCLUDED), [])])
    paths.update(Path(name) for name in discovered.splitlines())
    return sorted(path for path in paths if path.is_file() and path.suffix.lower() in REFERENCE_SUFFIXES
                  and path.stat().st_size <= 2_000_000 and not any(part.lower() in EXCLUDED for part in path.parts)
                  and not path.name.startswith(".env"))


def collect(args):
    repo = Path(output(["git", "rev-parse", "--show-toplevel"]).strip()).resolve(strict=True)
    agent = args.agent_root.resolve(strict=True)
    releases = args.release_root.resolve(strict=True)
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
    for identifier in output(["docker", "ps", "-aq", "--no-trunc"]).splitlines():
        container = json.loads(output(["docker", "inspect", identifier]))[0]
        name = container["Name"].lstrip("/")
        containers.append({"id": identifier, "name": name, "image": container["Image"], "state": container["State"]["Status"]})
        images[container["Image"]]["containers"].append(name)
        labels = container.get("Config", {}).get("Labels") or {}
        config_paths.update(Path(name) for name in labels.get("com.docker.compose.project.config_files", "").split(",") if name)
    paths = set(reference_paths(repo, agent, releases)) | {path for path in config_paths if path.is_file()}
    paths = {path for path in paths if not (path.parent.resolve() == args.output.parent.resolve()
                                           and path.name.startswith("m1-"))}
    for path in sorted(paths):
        try:
            text = path.read_text(encoding="utf-8-sig")
        except (UnicodeError, OSError):
            continue
        hashes = {match.lower() for match in HEX_ID.findall(text)}
        for image in images.values():
            digest = image["id"].split(":", 1)[1]
            if any(digest.startswith(value) for value in hashes) or any(tag in text for tag in image["tags"]):
                image["referencePaths"].append(str(path))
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
        image["classification"] = "protected" if image["protection"] else "review-candidate"
    candidates = {image["id"] for image in images.values() if image["classification"] == "review-candidate"}
    for image in images.values():
        image["layerCount"] = len(image["layers"])
        image["layersSharedWithProtectedImages"] = sum(any(owner not in candidates for owner in layer_owners[layer])
                                                        for layer in image["layers"])
        image["exclusiveLayersInCandidateSet"] = sum(all(owner in candidates for owner in layer_owners[layer])
                                                    for layer in image["layers"])
    runtime = agent / ".local/runtime/backend"
    record = json.loads((agent / ".local/backend.pid.json").read_text(encoding="utf-8-sig"))
    ready = json.loads((Path(record["controlDirectory"]) / "identity.json").read_text(encoding="utf-8-sig"))
    live_jar_hash = None
    jars = []
    texts = []
    for path in sorted(paths):
        try:
            texts.append((str(path), path.read_text(encoding="utf-8-sig")))
        except (OSError, UnicodeError):
            continue
        if path.name == "deployment-result.json":
            try:
                receipt = json.loads(texts[-1][1])
                if (receipt.get("status") == "deployed" and receipt.get("processId") == record.get("processId")
                        and receipt.get("instanceId") == record.get("instanceId")):
                    live_jar_hash = receipt.get("runtimeSha256")
            except (ValueError, AttributeError):
                continue
    for path in sorted(runtime.glob("*/local-ai-agent.jar")):
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        references = [name for name, text in texts if digest in text or path.parent.name in text]
        reasons = []
        if digest == live_jar_hash:
            reasons.append("Accepted deployment matches the recorded live instance; mutations still require managed preflight")
        if references:
            reasons.append("Referenced by retained release/recovery evidence")
        jars.append({"path": str(path.resolve()), "sizeBytes": path.stat().st_size, "sha256": digest,
                     "directoryHashMatches": path.parent.name == digest, "referencePaths": references,
                     "protection": reasons, "classification": "protected" if reasons else "review-candidate"})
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
    vhdx = args.vhdx.resolve(strict=True) if args.vhdx else None
    return {
        "observedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(), "mode": "read-only inventory; no deletion authorized",
        "sourceCommit": output(["git", "rev-parse", "HEAD"]).strip(), "referenceFilesScanned": len(paths),
        "containers": containers, "images": list(images.values()), "agentArchives": jars,
        "agentRecordedIdentity": {key: record.get(key) for key in ["processId", "startedAt", "instanceId"]},
        "agentReadyIdentityMatches": all(record.get(key) == ready.get(key) for key in ["processId", "startedAt", "instanceId"]),
        "cacheUsage": cache_status, "buildCachePartitions": build_cache_partitions(),
        "imageOnlyUsage": usage, "netReclaimableBytes": None,
        "vhdx": {"path": str(vhdx), "fileLengthBytes": vhdx.stat().st_size} if vhdx else None,
        "summary": {"imageCount": len(images), "protectedImages": len(images) - len(candidates), "reviewCandidateImages": len(candidates),
                    "imageInspectBytesLogicalSum": sum(image["inspectSizeBytes"] for image in images.values()),
                    "candidateInspectBytesLogicalSum": sum(images[identifier]["inspectSizeBytes"] for identifier in candidates),
                    "candidateUniqueImageBytesEngineView": sum(image_sizes[identifier]["Size"] - image_sizes[identifier]["SharedSize"]
                                                               for identifier in candidates if identifier in image_sizes),
                    "agentArchiveCount": len(jars), "agentArchiveBytes": sum(item["sizeBytes"] for item in jars)},
        "limitations": ["Image inspect sizes and Docker list disk usage are different containerd views and are not additive physical storage.",
                        "Shared layers and build cache prevent converting logical image totals into net reclaimable bytes.",
                        "VHDX file length is neither live data size nor reclaimable physical disk space.",
                        "Absence from scanned references is not proof that an image or archive is unused.",
                        "All review candidates require per-object review, authorization and a fresh reference check before deletion."],
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--agent-root", type=Path, required=True)
    parser.add_argument("--release-root", type=Path, required=True)
    parser.add_argument("--vhdx", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.output.exists():
        raise FileExistsError("Choose a new inventory output")
    report = collect(args)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"output": str(args.output.resolve()), "summary": report["summary"],
                      "netReclaimableBytes": report["netReclaimableBytes"], "cacheUsageAvailable": report["cacheUsage"]["available"]}))
