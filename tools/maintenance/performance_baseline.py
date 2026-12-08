import argparse
import concurrent.futures
import datetime
import gzip
import hashlib
import json
import statistics
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path


def command_json(command):
    return json.loads(subprocess.check_output(command, stderr=subprocess.DEVNULL, timeout=30))


def runtime():
    services = []
    for name in ("backend", "frontend", "gying-source", "social-publisher", "nginx"):
        try:
            container = command_json(["docker", "inspect", f"gying-movie-{name}-1"])[0]
            services.append({
                "service": name,
                "image": container["Image"],
                "startedAt": container["State"]["StartedAt"],
                "restartCount": container["RestartCount"],
            })
        except (subprocess.SubprocessError, KeyError, ValueError):
            services.append({"service": name, "available": False})
    return services


def sample(opener, base_url, path):
    started = time.perf_counter()
    request = urllib.request.Request(base_url + path, headers={"Accept-Encoding": "gzip"})
    try:
        response = opener.open(request, timeout=30)
    except urllib.error.HTTPError as error:
        response = error
    except (OSError, urllib.error.URLError):
        return {"ok": False, "transportError": True, "elapsedMs": round((time.perf_counter() - started) * 1000, 3)}
    with response:
        wire = response.read()
        elapsed = round((time.perf_counter() - started) * 1000, 3)
        body = gzip.decompress(wire) if response.headers.get("Content-Encoding") == "gzip" else wire
        result = {
            "ok": response.status == 200,
            "status": response.status,
            "elapsedMs": elapsed,
            "wireBytes": len(wire),
            "decodedBytes": len(body),
            "cacheControl": response.headers.get("Cache-Control"),
            "etag": response.headers.get("ETag"),
        }
    if result["ok"] and path.startswith("/api/"):
        try:
            document = json.loads(body)
            if "records" in document:
                result["total"] = document["total"]
                result["ids"] = [record["id"] for record in document["records"]]
                result["fieldCount"] = len(document["records"][0]) if document["records"] else 0
            if "recentHot" in document:
                result["homePages"] = {
                    name: {"total": page.get("total"), "count": len(page.get("records", [])),
                           "ids": [record.get("id") for record in page.get("records", [])]}
                    for name, page in document.items() if isinstance(page, dict) and "records" in page
                }
            if "movie" in document:
                result["movieId"] = document["movie"]["id"]
                result["resourceCount"] = len(document.get("resources", []))
            result["contentSha256"] = hashlib.sha256(json.dumps(document, ensure_ascii=False, sort_keys=True).encode()).hexdigest()
        except (ValueError, KeyError, TypeError):
            result["ok"] = False
            result["invalidPayload"] = True
    return result


def sample_home_components(opener, base_url):
    paths = {
        "recentHot": "/api/movies/list?page=1&size=8&sort=recent_hot",
        "mv": "/api/movies/list?page=1&size=30&category=mv&sort=featured",
        "tv": "/api/movies/list?page=1&size=30&category=tv&sort=featured",
        "ac": "/api/movies/list?page=1&size=30&category=ac&sort=featured",
    }
    started = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as executor:
        futures = {name: executor.submit(sample, opener, base_url, path) for name, path in paths.items()}
        components = {name: future.result() for name, future in futures.items()}
    documents = {name: {"total": item.get("total"), "ids": item.get("ids", [])}
                 for name, item in components.items()}
    return {
        "ok": all(item["ok"] for item in components.values()),
        "status": 200 if all(item["ok"] for item in components.values()) else None,
        "elapsedMs": round((time.perf_counter() - started) * 1000, 3),
        "wireBytes": sum(item.get("wireBytes", 0) for item in components.values()),
        "decodedBytes": sum(item.get("decodedBytes", 0) for item in components.values()),
        "components": components,
        "homePages": documents,
        "contentSha256": hashlib.sha256(json.dumps(documents, ensure_ascii=False, sort_keys=True).encode()).hexdigest(),
    }


def run(args):
    base = urllib.parse.urlsplit(args.base_url)
    if base.scheme != "http" or base.hostname not in ("localhost", "127.0.0.1", "::1") or base.username or base.password or base.query or base.fragment:
        raise ValueError("Use a credential-free loopback HTTP origin")
    if not 1 <= args.samples <= 5 or args.interval < 3:
        raise ValueError("Use 1–5 samples and at least 3 seconds per request")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    base_url = args.base_url.rstrip("/")
    selection = sample(opener, base_url, "/api/movies/list?page=1&size=1")
    if not selection["ok"] or not selection.get("ids"):
        raise RuntimeError("Baseline movie selection failed")
    movie_id = selection["ids"][0]
    time.sleep(args.interval)
    tests = [
        ("list", "/api/movies/list?page=1&size=30"),
        ("card-list", "/api/movies/list?page=1&size=30&view=card"),
        ("home", "/api/movies/home"),
        ("home-components", None),
        ("featured-mv", "/api/movies/list?page=1&size=30&category=mv&sort=featured"),
        ("featured-tv", "/api/movies/list?page=1&size=30&category=tv&sort=featured"),
        ("featured-ac", "/api/movies/list?page=1&size=30&category=ac&sort=featured"),
        ("recent-hot", "/api/movies/list?page=1&size=8&sort=recent_hot"),
        ("rating", "/api/movies/list?page=1&size=30&category=mv&sort=rating"),
        ("deep-page", "/api/movies/list?page=500&size=30"),
        ("search", "/api/movies/list?page=1&size=30&keyword=" + urllib.parse.quote("星际穿越")),
        ("filters", "/api/movies/filters?category=mv"),
        ("detail", "/api/movies/" + urllib.parse.quote(movie_id)),
    ]
    if args.cases:
        selected = set(args.cases.split(","))
        unknown = selected.difference(name for name, _ in tests)
        if unknown:
            raise ValueError("Unknown cases: " + ",".join(sorted(unknown)))
        tests = [(name, path) for name, path in tests if name in selected]
    report = {
        "observedAt": datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=8))).isoformat(),
        "origin": base_url,
        "samplesPerCase": args.samples,
        "intervalSeconds": args.interval,
        "runtimeBefore": runtime(),
        "cases": [],
        "limitations": [
            "Small serial samples measure this runtime, not capacity or P95/P99.",
            "The first request may hit an existing cache; it is not a proven cold start.",
            "Non-200 responses are failures and excluded from success latency summaries.",
            "Normal public GET telemetry is recorded by the application.",
        ],
    }
    for name, path in tests:
        observations = []
        for _ in range(args.samples):
            observations.append(sample_home_components(opener, base_url) if name == "home-components"
                                else sample(opener, base_url, path))
            time.sleep(args.interval * (4 if name == "home-components" else 1))
        successful = [entry["elapsedMs"] for entry in observations if entry["ok"]]
        case = {"name": name, "path": path, "observations": observations}
        if successful:
            case["medianMs"] = round(statistics.median(successful), 3)
            case["minMs"] = min(successful)
            case["maxMs"] = max(successful)
        report["cases"].append(case)
        print(json.dumps({"case": name, "successful": len(successful), "samples": args.samples, "medianMs": case.get("medianMs")}), flush=True)
    report["runtimeAfter"] = runtime()
    report["sameRuntime"] = report["runtimeBefore"] == report["runtimeAfter"]
    report["passed"] = report["sameRuntime"] and all(
        observation["ok"] for case in report["cases"] for observation in case["observations"])
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"output": str(args.output.resolve()), "passed": report["passed"]}), flush=True)
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://127.0.0.1:18880")
    parser.add_argument("--samples", type=int, default=3)
    parser.add_argument("--interval", type=float, default=3)
    parser.add_argument("--cases", help="Comma-separated cases; omit unsupported endpoints on older versions")
    parser.add_argument("--output", type=Path, required=True)
    raise SystemExit(run(parser.parse_args()))
