"""Check reviewed immutable GHCR layer bytes without pulling, extracting, or deleting an image."""
import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import re
import time
import urllib.parse
import urllib.request
import zlib


REPOSITORY = "https://ghcr.io/openclaw/openclaw"
ORIGIN = "https://ghcr.io"
PREFIX = ORIGIN + "/v2/openclaw/openclaw"
DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
CHUNK = 64 * 1024
METADATA_BYTES = 1024 * 1024
COMPRESSED_BYTES = 1_137_207_318
UNCOMPRESSED_BYTES = 6 * 1024 ** 3
WALL_SECONDS = 900
CPU_SECONDS = 180
TRANSFER_BYTES_PER_SECOND = 8 * 1024 ** 2
OUTPUT_BYTES = 8 * 1024 ** 2
GZIP_TYPES = {"application/vnd.oci.image.layer.v1.tar+gzip",
              "application/vnd.docker.image.rootfs.diff.tar.gzip"}


def unique_pairs(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Duplicate JSON field")
        result[key] = value
    return result


def decode(content):
    return json.loads(content, object_pairs_hook=unique_pairs)


def descriptor(value):
    if (not isinstance(value, dict) or not DIGEST.fullmatch(str(value.get("digest", "")))
            or type(value.get("size")) is not int or not 0 < value["size"] <= COMPRESSED_BYTES):
        raise ValueError("Invalid reviewed OCI descriptor")
    return value


def expectation(content):
    if len(content) > METADATA_BYTES:
        raise ValueError("Reviewed metadata exceeds the byte budget")
    value = decode(content)
    if (value.get("repository") != REPOSITORY or value.get("architecture") != "amd64"
            or value.get("os") != "linux" or not DIGEST.fullmatch(str(value.get("imageId", "")))):
        raise ValueError("Unreviewed repository, platform, or immutable image")
    for name in ("index", "platformManifest", "configuration"):
        entry = value.get(name, {})
        descriptor({"digest": entry.get("digest"), "size": entry.get("bytes")})
    if value["index"]["digest"] != value["imageId"]:
        raise ValueError("The reviewed index identity differs")
    layers, diff_ids = value.get("layerHeadReceipts"), value.get("localDiffIds")
    if not isinstance(layers, list) or not 1 <= len(layers) <= 100 or not isinstance(diff_ids, list):
        raise ValueError("Invalid reviewed layer sequence")
    if len(layers) != len(diff_ids) or any(not DIGEST.fullmatch(str(item)) for item in diff_ids):
        raise ValueError("Invalid reviewed diffID sequence")
    for entry in layers:
        descriptor({"digest": entry.get("digest"), "size": entry.get("expectedCompressedBytes")})
    size = sum(entry["expectedCompressedBytes"] for entry in layers)
    if type(value.get("totalCompressedLayerBytes")) is not int or size != value["totalCompressedLayerBytes"] or size > COMPRESSED_BYTES:
        raise ValueError("The reviewed compressed byte scope differs")
    return value


class Budget:
    def __init__(self):
        self.wall_start = time.monotonic()
        self.cpu_start = time.process_time()
        self.compressed = 0
        self.uncompressed = 0
        self.output = 0

    def check(self):
        if time.monotonic() - self.wall_start >= WALL_SECONDS or time.process_time() - self.cpu_start >= CPU_SECONDS:
            raise TimeoutError("Fixed execution budget exhausted")

    def add(self, kind, count):
        if kind != "output":
            self.check()
        limits = {"compressed": COMPRESSED_BYTES, "uncompressed": UNCOMPRESSED_BYTES, "output": OUTPUT_BYTES}
        if count < 0 or getattr(self, kind) + count > limits[kind]:
            raise ValueError("Fixed byte budget exhausted")
        setattr(self, kind, getattr(self, kind) + count)

    def pace(self):
        delay = self.wall_start + self.compressed / TRANSFER_BYTES_PER_SECOND - time.monotonic()
        if delay > 0:
            time.sleep(min(delay, 1))
        self.check()


def checked_url(url):
    parsed = urllib.parse.urlsplit(url)
    if (parsed.scheme != "https" or parsed.hostname not in {"ghcr.io", "pkg-containers.githubusercontent.com"}
            or parsed.username is not None or parsed.password is not None or parsed.port not in (None, 443)
            or parsed.fragment):
        raise ValueError("Unreviewed registry or blob authority")
    return parsed


class ScopedRedirect(urllib.request.HTTPRedirectHandler):
    max_redirections = 5
    max_repeats = 2

    def redirect_request(self, request, response, code, message, headers, new_url):
        target = checked_url(new_url)
        original = checked_url(request.full_url)
        if code not in (301, 302, 303, 307, 308) or request.get_method() != "GET":
            raise ValueError("Unreviewed registry redirect method")
        safe = {key: value for key, value in request.header_items()
                if key.lower() in {"user-agent", "accept", "accept-encoding"}}
        if original.hostname == target.hostname == "ghcr.io":
            authorization = request.get_header("Authorization")
            if authorization:
                safe["Authorization"] = authorization
        return urllib.request.Request(new_url, headers=safe, method="GET")


class Registry:
    def __init__(self, budget):
        self.budget = budget
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), ScopedRedirect())
        self.token = None

    def open(self, url):
        checked_url(url)
        self.budget.check()
        headers = {"User-Agent": "GYing-bounded-layer-check", "Accept-Encoding": "identity",
                   "Accept": "application/vnd.oci.image.index.v1+json, application/vnd.oci.image.manifest.v1+json, "
                             "application/vnd.docker.distribution.manifest.v2+json"}
        if self.token and urllib.parse.urlsplit(url).hostname == "ghcr.io":
            headers["Authorization"] = "Bearer " + self.token
        response = self.opener.open(urllib.request.Request(url, headers=headers), timeout=10)
        if response.status != 200 or response.headers.get("Content-Encoding", "identity") != "identity":
            response.close()
            raise ValueError("Registry status or content encoding differs")
        return response

    def metadata(self, url, expected_digest=None, expected_size=None, limit=METADATA_BYTES):
        with self.open(url) as response:
            content = response.read(limit + 1)
        self.budget.check()
        if len(content) > limit or expected_size is not None and len(content) != expected_size:
            raise ValueError("Registry metadata byte scope differs")
        if expected_digest and "sha256:" + hashlib.sha256(content).hexdigest() != expected_digest:
            raise ValueError("Registry metadata digest differs")
        return decode(content)

    def authenticate(self):
        credentials = self.metadata(ORIGIN + "/token?service=ghcr.io&scope=repository%3Aopenclaw%2Fopenclaw%3Apull",
                                    limit=CHUNK)
        token = credentials.get("token") or credentials.get("access_token")
        if not isinstance(token, str) or not 16 <= len(token) <= 32768 or "\r" in token or "\n" in token:
            raise ValueError("Anonymous pull token shape differs")
        self.token = token


def manifests(registry, reviewed):
    index = registry.metadata(PREFIX + "/manifests/" + reviewed["imageId"], reviewed["imageId"], reviewed["index"]["bytes"])
    platforms = [entry for entry in index.get("manifests", [])
                 if entry.get("platform", {}).get("architecture") == "amd64" and entry.get("platform", {}).get("os") == "linux"]
    if len(platforms) != 1:
        raise ValueError("The reviewed platform must select exactly one descriptor")
    selected = descriptor(platforms[0])
    if selected["digest"] != reviewed["platformManifest"]["digest"] or selected["size"] != reviewed["platformManifest"]["bytes"]:
        raise ValueError("The reviewed platform manifest differs")
    manifest = registry.metadata(PREFIX + "/manifests/" + selected["digest"], selected["digest"], selected["size"])
    config_entry = descriptor(manifest.get("config"))
    if config_entry["digest"] != reviewed["configuration"]["digest"] or config_entry["size"] != reviewed["configuration"]["bytes"]:
        raise ValueError("The reviewed configuration differs")
    config = registry.metadata(PREFIX + "/blobs/" + config_entry["digest"], config_entry["digest"], config_entry["size"])
    if (config.get("architecture") != "amd64" or config.get("os") != "linux"
            or config.get("rootfs", {}).get("type") != "layers"
            or config.get("rootfs", {}).get("diff_ids") != reviewed["localDiffIds"]):
        raise ValueError("The exact ordered configuration diffIDs differ")
    layers = manifest.get("layers")
    if not isinstance(layers, list) or len(layers) != len(reviewed["layerHeadReceipts"]):
        raise ValueError("The reviewed layer sequence differs")
    for current, original in zip(layers, reviewed["layerHeadReceipts"]):
        descriptor(current)
        if (current["digest"] != original["digest"] or current["size"] != original["expectedCompressedBytes"]
                or current.get("mediaType") not in GZIP_TYPES):
            raise ValueError("The reviewed layer identity, size, or supported encoding differs")
    return layers


class LayerVerifier:
    def __init__(self, entry, diff_id, budget):
        self.entry, self.diff_id, self.budget = entry, diff_id, budget
        self.compressed_sha = hashlib.sha256()
        self.uncompressed_sha = hashlib.sha256()
        self.compressed_bytes = 0
        self.uncompressed_bytes = 0
        self.inflater = zlib.decompressobj(31)

    def feed(self, content):
        if len(content) > CHUNK or self.compressed_bytes + len(content) > self.entry["size"]:
            raise ValueError("Layer compressed byte scope differs")
        self.budget.add("compressed", len(content))
        self.compressed_bytes += len(content)
        self.compressed_sha.update(content)
        pending = content
        while True:
            decoded = self.inflater.decompress(pending, CHUNK)
            self.budget.add("uncompressed", len(decoded))
            self.uncompressed_bytes += len(decoded)
            self.uncompressed_sha.update(decoded)
            if self.inflater.unused_data:
                raise ValueError("Trailing bytes or concatenated gzip members are not supported")
            pending = self.inflater.unconsumed_tail
            if not pending and len(decoded) < CHUNK:
                break

    def snapshot(self):
        return {"compressedBytesRead": self.compressed_bytes, "uncompressedBytesRead": self.uncompressed_bytes,
                "compressedSha256": self.compressed_sha.hexdigest(), "uncompressedSha256": self.uncompressed_sha.hexdigest()}

    def finish(self):
        if (self.compressed_bytes != self.entry["size"] or not self.inflater.eof
                or "sha256:" + self.compressed_sha.hexdigest() != self.entry["digest"]
                or "sha256:" + self.uncompressed_sha.hexdigest() != self.diff_id):
            raise ValueError("Layer size, gzip completion, compressed digest, or diffID differs")
        return {**self.snapshot(), "verified": True}


def save(directory, name, value, budget):
    content = (json.dumps(value, indent=2) + "\n").encode("utf-8")
    budget.add("output", len(content))
    with (directory / name).open("xb") as stream:
        stream.write(content)


def verify_layers(registry, layers, reviewed, directory, result, budget):
    completed = {}
    for number, (entry, diff_id) in enumerate(zip(layers, reviewed["localDiffIds"])):
        receipt = {"index": number, "digest": entry["digest"], "expectedDiffId": diff_id,
                   "expectedCompressedBytes": entry["size"], "verified": False, "reusedFromIndex": None}
        result["layers"].append(receipt)
        previous = completed.get(entry["digest"])
        verifier = LayerVerifier(entry, diff_id, budget)
        try:
            if previous is not None:
                if previous["expectedDiffId"] != diff_id or previous["expectedCompressedBytes"] != entry["size"]:
                    raise ValueError("A repeated blob maps to different reviewed content")
                receipt.update({key: previous[key] for key in verifier.snapshot()})
                receipt.update(verified=True, reusedFromIndex=previous["index"])
            else:
                with registry.open(PREFIX + "/blobs/" + entry["digest"]) as response:
                    length = response.headers.get("Content-Length", "")
                    if not length.isdecimal() or int(length) != entry["size"]:
                        raise ValueError("Layer response length differs")
                    while True:
                        budget.check()
                        content = response.read(min(CHUNK, entry["size"] - verifier.compressed_bytes + 1))
                        if not content:
                            break
                        verifier.feed(content)
                        budget.pace()
                receipt.update(verifier.finish())
                completed[entry["digest"]] = receipt
        except Exception as error:
            receipt.update(verifier.snapshot(), errorType=type(error).__name__)
            raise
        finally:
            save(directory, "layer-{:03d}.json".format(number), receipt, budget)
    result["verificationComplete"] = all(entry["verified"] for entry in result["layers"])


def plan(reviewed, content):
    return {"repository": REPOSITORY, "imageId": reviewed["imageId"], "platform": "linux/amd64",
            "expectationSha256": hashlib.sha256(content).hexdigest(), "layerReferences": len(reviewed["localDiffIds"]),
            "uniqueCompressedBlobs": len({entry["digest"] for entry in reviewed["layerHeadReceipts"]}),
            "expectedReferencedCompressedBytes": reviewed["totalCompressedLayerBytes"],
            "budgets": {"compressedBytes": COMPRESSED_BYTES, "uncompressedBytes": UNCOMPRESSED_BYTES,
                        "wallSeconds": WALL_SECONDS, "processCpuSeconds": CPU_SECONDS, "chunkBytes": CHUNK,
                        "transferBytesPerSecond": TRANSFER_BYTES_PER_SECOND, "outputBytes": OUTPUT_BYTES},
            "uncompressedBudgetIsSafetyCeilingNotMeasuredImageSize": True,
            "engineRestoreProven": False, "runnableRestoreProven": False, "futureAvailabilityGuaranteed": False,
            "deletionAuthorized": False, "productionChanged": False, "rootFilesystemWritten": False,
            "credentialsOrSignedUrlsExported": False}


def cgroup_counters():
    root = Path("/sys/fs/cgroup")
    result = {}
    for name in ("memory.max", "memory.swap.max", "memory.peak", "memory.events", "cpu.max", "cpu.stat"):
        path = root / name
        if path.is_file():
            with path.open("rb") as stream:
                content = stream.read(1025)
            if len(content) > 1024 or not re.fullmatch(rb"[a-z0-9_ \n]+", content):
                raise ValueError("Cgroup counter shape differs")
            result[name] = content.decode("ascii").strip()
    return result


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--expectation", type=Path, required=True)
    parser.add_argument("--execute", action="store_true")
    parser.add_argument("--output", type=Path)
    options = parser.parse_args(arguments)
    budget, result, directory = Budget(), {"verificationComplete": False, "layers": []}, None
    try:
        with options.expectation.open("rb") as stream:
            content = stream.read(METADATA_BYTES + 1)
        reviewed = expectation(content)
        result.update(plan(reviewed, content))
        if not options.execute:
            print(json.dumps({**result, "planOnly": True}, indent=2))
            return 0
        if options.output is None or not options.output.is_dir() or options.output.is_symlink():
            raise ValueError("Execution requires a new empty evidence directory")
        directory = options.output.resolve(strict=True)
        if next(directory.iterdir(), None) is not None:
            directory = None
            raise ValueError("Never replace existing evidence")
        save(directory, "plan.json", result, budget)
        registry = Registry(budget)
        registry.authenticate()
        layers = manifests(registry, reviewed)
        result["metadataRevalidated"] = True
        verify_layers(registry, layers, reviewed, directory, result, budget)
    except Exception as error:
        result["errorType"] = type(error).__name__
    result.update(observedAt=dt.datetime.now(dt.timezone.utc).isoformat(),
                  downloadedCompressedBytes=budget.compressed, processedUncompressedBytes=budget.uncompressed,
                  wallSeconds=time.monotonic() - budget.wall_start, processCpuSeconds=time.process_time() - budget.cpu_start)
    result["cgroupCounters"] = cgroup_counters()
    if directory is not None:
        save(directory, "result.json", result, budget)
    print(json.dumps({key: value for key, value in result.items() if key != "layers"}, indent=2))
    return 0 if result["verificationComplete"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
