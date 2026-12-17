"""Read-only, credential-free transfer-failure census.

Raw task errors and link hashes stay in process memory. Only whitelisted stages,
reason codes, counts and optional requested task/movie IDs leave this module.
A creation-time cutoff selects a cohort; status is observed at query time.
"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import re
import subprocess
import sys
from typing import NamedTuple

CHINA = timezone(timedelta(hours=8))
PROVIDERS = ("QUARK", "BAIDU", "XUNLEI")
FAILURE_STATUSES = frozenset({"FAILED", "ACTION_REQUIRED"})
KNOWN_STATUSES = frozenset({"PENDING", "RUNNING", "SUBMITTED", "SUCCEEDED", "FAILED",
                            "ACTION_REQUIRED", "WAITING_SHARE", "CANCELED", "UNKNOWN"})
KNOWN_ORIGINS = frozenset({"QQ_BOT", "GYING_WEEKLY_ONE_SHOT", "GYING_RECENT_ONE_SHOT",
                           "GYING_LATEST_ONE_SHOT", "GYING_HOME_LATEST_ONE_SHOT",
                           "RESOURCE_HUB", "GYING_SOURCE", "P2P_ARCHIVE", "WEBSITE_SEARCH"})
STAGES = {
    "SOURCE_SCOPE": "来源内容识别", "SOURCE_DIRECTORY": "原分享目录读取",
    "SOURCE_SHARE_VERIFY": "原分享校验", "TRANSFER": "远端转存执行",
    "OWN_SHARE_CREATE": "自有分享创建", "OWN_SHARE_VERIFY": "自有分享核验",
    "SAVED_DIRECTORY_VERIFY": "已保存目录核验", "PRECHECK": "执行前配置或会话检查",
    "API": "未保留具体阶段的接口调用", "LEGACY": "旧记录未保留阶段",
}
REASONS = {
    "SEASON_IDENTITY": "未核实目标季身份", "MOVIE_IDENTITY": "未核实目标电影身份",
    "PROGRAM_IDENTITY": "未核实目标节目身份", "SERIES_IDENTITY": "未核实未指定季数的剧集范围", "YEAR_CONFLICT": "年份冲突",
    "TYPE_CONFLICT": "电影与剧集类型冲突", "CONTENT_CONFLICT": "实际内容冲突",
    "SCAN_INCOMPLETE": "扫描达到限额或清单不完整", "DIRECTORY_CHANGED": "目录清单变化",
    "UNSAFE_CONTENT": "目录包含不可安全转存内容", "METADATA_UNAVAILABLE": "辅助元数据暂不可用",
    "NO_DIRECT_MEDIA": "识别范围内无直接视频", "NO_ALLOWED_FILES": "未找到符合筛选策略的文件",
    "SOURCE_LINK_INVALID": "原分享失效、取消或不存在", "SOURCE_SHARE_BLOCKED": "原分享受网盘策略限制",
    "SOURCE_CODE_REQUIRED": "原分享需要提取码", "BAIDU_NEG_21": "百度原分享目录返回-21",
    "ACCOUNT_SESSION_INVALID": "已明确的账号会话失效", "ACCOUNT_SHARE_BLOCKED": "自有分享被网盘策略拒绝",
    "POLICY_REJECTED": "网盘策略拒绝，旧记录未明确责任主体", "NETWORK_OR_HTTP": "网络或HTTP调用失败",
    "SAVED_PATH_EMPTY": "已保存路径为空", "NO_SAVED_MEDIA": "已保存内容中未找到可分享的视频", "MISSING_SHARE_ID": "上游未返回自有分享ID",
    "PATH_NOT_FOUND": "目标保存路径不存在", "OWN_SHARE_INVALID": "自有分享核验失败",
    "SAVED_DIRECTORY_UNAVAILABLE": "已保存目录不可用", "SHARE_REFRESH_FAILED": "自有分享刷新失败",
    "CONFIGURATION": "必要配置缺失或不可用", "QUOTA_EXCEEDED": "网盘容量或配额不足",
    "LEGACY_CHALLENGE_UNDETERMINED": "旧百度验证提示缺少阶段和原始返回码",
    "LEGACY_MISSING_DETAIL": "旧错误未保留足够细节", "UNCLASSIFIED": "现有证据不能确定原因",
}


class Diagnosis(NamedTuple):
    stage: str
    reason: str


def diagnosis(provider: str, error: str | None, phase: str | None = None) -> Diagnosis:
    """Classify by explicit stage before interpreting an ambiguous provider message."""
    raw = str(error or "").strip()
    text = raw.casefold()
    if provider == "BAIDU":
        code = raw.upper().split(";", 1)[0].split(":", 1)[0].strip()
        fixed = {
            "BAIDU_API_NEG_21_SOURCE_DIRECTORY": ("SOURCE_DIRECTORY", "BAIDU_NEG_21"),
            "CHALLENGE_REQUIRED": ("LEGACY", "LEGACY_CHALLENGE_UNDETERMINED"),
            "SOURCE_NO_ALLOWED_FILES": ("SOURCE_DIRECTORY", "NO_ALLOWED_FILES"),
            "SOURCE_INVALID": ("SOURCE_SHARE_VERIFY", "SOURCE_LINK_INVALID"),
            "HTTP_REJECTED": ("API", "NETWORK_OR_HTTP"),
            "SESSION_INVALID": ("PRECHECK", "ACCOUNT_SESSION_INVALID"),
            "SESSION_EXPIRED": ("PRECHECK", "ACCOUNT_SESSION_INVALID"),
            "SESSION_NOT_CONNECTED": ("PRECHECK", "ACCOUNT_SESSION_INVALID"),
            "ACCOUNT_CHANGED": ("PRECHECK", "ACCOUNT_SESSION_INVALID"),
            "BAIDU_API_NEG_6_ACCOUNT_TOKEN": ("PRECHECK", "ACCOUNT_SESSION_INVALID"),
        }
        if code in fixed:
            return Diagnosis(*fixed[code])
        stage = ("SOURCE_DIRECTORY" if "source_directory" in text else
                 "SOURCE_SHARE_VERIFY" if "source_verify" in text else
                 "OWN_SHARE_VERIFY" if "own_share" in text else
                 "TRANSFER" if phase in {"TRANSFER_INTENT", "TRANSFER_SUBMITTED", "TRANSFERRED"} else "LEGACY")
        return Diagnosis(stage, "LEGACY_MISSING_DETAIL" if not raw else "UNCLASSIFIED")

    if ("quark source" in text and ("season" in text or "movie" in text or "program" in text or "series" in text)
            or "does not match the target" in text or "target directory" in text
            or "source media type" in text or "source year" in text):
        if "scope=metadata_unavailable" in text:
            reason = "METADATA_UNAVAILABLE"
        elif "scope=incomplete" in text or "scan limit" in text or "scan incomplete" in text:
            reason = "SCAN_INCOMPLETE"
        elif "scope=changed" in text or "directory changed" in text or "inventory changed" in text:
            reason = "DIRECTORY_CHANGED"
        elif "scope=unsafe" in text:
            reason = "UNSAFE_CONTENT"
        elif "scope=empty" in text or "no direct video" in text:
            reason = "NO_DIRECT_MEDIA"
        elif "year" in text and ("does not match" in text or "conflict" in text or "mismatch" in text):
            reason = "YEAR_CONFLICT"
        elif "media type" in text or "type conflict" in text or "movie" in text and "is tv" in text:
            reason = "TYPE_CONFLICT"
        elif "does not match" in text or "scope=conflict" in text:
            reason = "CONTENT_CONFLICT"
        elif "movie" in text:
            reason = "MOVIE_IDENTITY"
        elif "program" in text:
            reason = "PROGRAM_IDENTITY"
        elif "series" in text:
            reason = "SERIES_IDENTITY"
        else:
            reason = "SEASON_IDENTITY"
        return Diagnosis("SOURCE_SCOPE", reason)

    if "has no" in text and ("direct video" in text or "source" in text and "video" in text):
        return Diagnosis("SOURCE_SCOPE", "NO_DIRECT_MEDIA")
    if "saved" in text and "has no" in text and "media file" in text and "share creation failed" not in text and "refresh" not in text:
        return Diagnosis("SAVED_DIRECTORY_VERIFY", "NO_SAVED_MEDIA")
    if "saved" in text and "path" in text and "not exist" in text and "share creation failed" not in text and "refresh" not in text:
        return Diagnosis("SAVED_DIRECTORY_VERIFY", "PATH_NOT_FOUND")
    if provider == "XUNLEI" and "no video" in text:
        return Diagnosis("SOURCE_DIRECTORY", "NO_DIRECT_MEDIA")
    if "read quark share directory failed" in text or "read xunlei share directory failed" in text:
        stage = "SOURCE_DIRECTORY"
    elif "share creation failed" in text or "create share failed" in text:
        stage = "OWN_SHARE_CREATE"
    elif "run failed" in text or "transfer failed" in text:
        stage = "TRANSFER"
    elif "saved folder unavailable" in text or "saved directory" in text and "unavailable" in text:
        return Diagnosis("SAVED_DIRECTORY_VERIFY", "SAVED_DIRECTORY_UNAVAILABLE")
    elif "refresh" in text:
        return Diagnosis("OWN_SHARE_VERIFY", "SHARE_REFRESH_FAILED")
    elif "re-share" in text or "reshare" in text or "share invalid" in text or "share url invalid" in text:
        return Diagnosis("OWN_SHARE_VERIFY", "OWN_SHARE_INVALID")
    elif "scan limit" in text or "scan incomplete" in text or "scope=incomplete" in text:
        return Diagnosis("SOURCE_SCOPE", "SCAN_INCOMPLETE")
    elif "no direct video" in text:
        return Diagnosis("SOURCE_SCOPE", "NO_DIRECT_MEDIA")
    elif any(token in text for token in ("not configured", "configuration", "config missing", "missing config", "no tasklist", "未配置")):
        return Diagnosis("PRECHECK", "CONFIGURATION")
    else:
        stage = "LEGACY"

    if any(token in text for token in ("quota", "insufficient space", "空间不足", "容量不足", "配额")):
        reason = "QUOTA_EXCEEDED"
    elif any(token in text for token in ("session expired", "login expired", "not logged", "登录失效", "未登录", "登录过期")):
        reason = "ACCOUNT_SESSION_INVALID"
    elif any(token in text for token in ("share actor banned", "分享者封禁", "分享者被封", "share creator banned")) or "分享者" in text and "封禁" in text:
        reason = "SOURCE_SHARE_BLOCKED"
    elif any(token in text for token in ("当前用户分享封禁", "current user banned", "current user share banned")) or "当前用户" in text and "封禁" in text:
        reason = "ACCOUNT_SHARE_BLOCKED" if stage == "OWN_SHARE_CREATE" else "POLICY_REJECTED"
    elif any(token in text for token in ("banned", "封禁", "blocked by policy")):
        reason = "POLICY_REJECTED"
    elif any(token in text for token in ("提取码", "passcode", "password required", "pwd required")):
        reason = "SOURCE_CODE_REQUIRED"
    elif stage == "OWN_SHARE_CREATE" and "saved" in text and "is empty" in text:
        reason = "SAVED_PATH_EMPTY"
    elif stage == "OWN_SHARE_CREATE" and ("saved" in text and "has no" in text and "media file" in text or any(token in text for token in ("no saved media", "no saved video", "saved video missing", "无已保存", "没有可分享"))):
        reason = "NO_SAVED_MEDIA"
    elif "share_id" in text or "share id" in text:
        reason = "MISSING_SHARE_ID"
    elif stage == "OWN_SHARE_CREATE" and any(token in text for token in ("path not found", "path does not exist", "路径不存在")):
        reason = "PATH_NOT_FOUND"
    elif any(token in text for token in ("失效", "取消", "不存在", "expired", "cancel", "not exist", "not found", "invalid share")):
        reason = "SOURCE_LINK_INVALID" if stage in {"SOURCE_DIRECTORY", "TRANSFER"} else "UNCLASSIFIED"
    elif any(token in text for token in ("request failed", "timeout", "timed out", "http", "connection", "请求失败", "网络")):
        reason = "NETWORK_OR_HTTP"
    elif not raw or re.fullmatch(r"(?:read (?:quark|xunlei) share directory|share creation|create share|quark-auto-save run|xunlei transfer) failed\s*[:：]?", text):
        reason = "LEGACY_MISSING_DETAIL"
    else:
        reason = "UNCLASSIFIED"
    return Diagnosis(stage, reason)


def parse_time(value: str) -> datetime:
    parsed = datetime.fromisoformat(value)
    if parsed.tzinfo is not None:
        parsed = parsed.astimezone(CHINA).replace(tzinfo=None)
    return parsed


def origin(value: object) -> str:
    text = str(value or "")
    return text if text in KNOWN_ORIGINS else "UNRECORDED" if not text or text == "null" else "OTHER_TAGGED"


def summarize(rows: list[dict], *, cutoff: datetime, since: datetime, focus_movies: tuple[str, ...] = ()) -> dict:
    result = {
        "observedAt": datetime.now(CHINA).isoformat(timespec="seconds"),
        "cohort": {"createdAtThrough": cutoff.isoformat(sep=" "), "recentCreatedAtFrom": since.isoformat(sep=" "),
                   "timezone": "Asia/Shanghai", "statusMeaning": "current status at observation, not reconstructed status at cutoff"},
        "providers": {},
        "limitations": ["Failure counts are task rows, not unique links, attempts, users or QQ replies.",
                        "SUBMITTED with a share URL is not relabelled SUCCEEDED.",
                        "Directory identity failures are not automatically counted as false rejections.",
                        "Legacy errors with no stage/code keep their uncertainty; AI cannot reconstruct missing evidence."],
    }
    for provider in PROVIDERS:
        all_rows = [r for r in rows if r.get("provider") == provider and parse_time(r["createdAt"]) <= cutoff]
        recent_rows = [r for r in all_rows if parse_time(r["createdAt"]) >= since]
        def aggregate(items):
            statuses = Counter(r["status"] if r.get("status") in KNOWN_STATUSES else "OTHER" for r in items)
            failures = [r for r in items if r.get("status") in FAILURE_STATUSES]
            stage_reason = Counter(diagnosis(provider, r.get("error"), r.get("phase")) for r in failures)
            by_origin = defaultdict(list)
            for row in items:
                by_origin[origin(row.get("origin"))].append(row)
            season_numbers = Counter(match.group(1) for row in failures
                                     if diagnosis(provider, row.get("error"), row.get("phase")).reason == "SEASON_IDENTITY"
                                     for match in [re.search(r"(?:explicit season|target season)\s+(\d{1,2})(?!\d)", str(row.get("error") or ""), re.IGNORECASE)] if match)
            return {"tasks": len(items), "statuses": dict(sorted(statuses.items())), "failureTasks": len(failures),
                    "failuresWithSavedPath": sum(bool(r.get("hasSavedPath")) for r in failures),
                    "seasonIdentityNumbers": dict(sorted(season_numbers.items(), key=lambda pair: int(pair[0]))),
                    "submittedWithShareUrl": sum(r.get("status") == "SUBMITTED" and bool(r.get("hasShareUrl")) for r in items),
                    "stageReasons": [{"stage": d.stage, "stageLabel": STAGES[d.stage], "reason": d.reason,
                                      "reasonLabel": REASONS[d.reason], "tasks": n}
                                     for d, n in sorted(stage_reason.items(), key=lambda pair: (-pair[1], pair[0]))],
                    "origins": {tag: {"tasks": len(group), "failureTasks": sum(r.get("status") in FAILURE_STATUSES for r in group),
                                      "sourceScopeFailures": sum(r.get("status") in FAILURE_STATUSES and diagnosis(provider, r.get("error"), r.get("phase")).stage == "SOURCE_SCOPE" for r in group),
                                      "failureReasons": dict(sorted(Counter(diagnosis(provider, r.get("error"), r.get("phase")).reason for r in group if r.get("status") in FAILURE_STATUSES).items()))}
                                for tag, group in sorted(by_origin.items())}}
        result["providers"][provider] = {"all": aggregate(all_rows), "recent": aggregate(recent_rows)}
        if focus_movies:
            focus = {}
            for movie in focus_movies:
                selected = [r for r in all_rows if r.get("movieId") == movie]
                hashes = {r.get("sourceHash") for r in selected if r.get("sourceHash")}
                focus[movie] = {"tasks": len(selected), "uniqueSourceHashes": len(hashes),
                                "missingSourceHashTasks": sum(not r.get("sourceHash") for r in selected),
                                "taskIds": sorted(int(r["id"]) for r in selected),
                                "withSavedPath": sum(bool(r.get("hasSavedPath")) for r in selected),
                                "statuses": dict(sorted(Counter(r["status"] for r in selected).items()))}
            result["providers"][provider]["focusMovies"] = focus
    return result


def query_rows(defaults_file: Path, cutoff: datetime) -> list[dict]:
    """Run SELECT only; never return server stderr or raw task text to the console."""
    if not defaults_file.is_absolute() or not defaults_file.is_file():
        raise ValueError("MySQL defaults file must be an existing absolute path")
    end = cutoff.strftime("%Y-%m-%d %H:%M:%S.%f")
    selects = []
    for provider, table in (("QUARK", "quark_transfer_task"), ("BAIDU", "baidu_transfer_task"), ("XUNLEI", "xunlei_transfer_task")):
        request = "CASE WHEN JSON_VALID(request_payload) THEN JSON_UNQUOTE(JSON_EXTRACT(request_payload, '$.origin')) END"
        phase = "phase" if provider == "BAIDU" else "NULL"
        selects.append(f"""SELECT JSON_OBJECT('provider','{provider}','id',id,'movieId',movie_id,
            'sourceHash',original_url_hash,'status',status,'error',last_error,'origin',{request},
            'phase',{phase},'hasSavedPath',saved_path IS NOT NULL AND saved_path<>'',
            'hasShareUrl',share_url IS NOT NULL AND share_url<>'',
            'createdAt',DATE_FORMAT(created_at,'%Y-%m-%d %H:%i:%s.%f'))
            FROM {table} WHERE created_at<='{end}'""")
    sql = ";\n".join(selects) + ";"
    try:
        proc = subprocess.run(["mysql", "--defaults-extra-file=" + str(defaults_file), "--batch", "--raw",
                               "--skip-column-names", "--default-character-set=utf8mb4", "gying"],
                              input=sql.encode("utf-8"), capture_output=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise RuntimeError("Read-only MySQL query could not complete") from exc
    if proc.returncode:
        raise RuntimeError("Read-only MySQL query failed (status " + str(proc.returncode) + ")")
    try:
        return [json.loads(line) for line in proc.stdout.decode("utf-8").splitlines() if line.strip()]
    except (ValueError, UnicodeDecodeError) as exc:
        raise RuntimeError("Unexpected MySQL result format; raw response suppressed") from exc


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--mysql", action="store_true", help="Use the existing read-only database connection")
    source.add_argument("--input-json", type=Path, help="Read private/offline task rows; raw values are never echoed")
    parser.add_argument("--mysql-defaults-file", type=Path, default=Path("G:/gying-secrets/mysql-backup.cnf"))
    parser.add_argument("--cutoff", required=True, help="Inclusive task creation cutoff in Shanghai time")
    parser.add_argument("--since", help="Inclusive recent-cohort creation start; default: six calendar days before cutoff day")
    parser.add_argument("--focus-movies", nargs="*", default=[])
    parser.add_argument("--output", type=Path, help="Optional path for the sanitized JSON only")
    args = parser.parse_args(argv)
    try:
        cutoff = parse_time(args.cutoff)
        since = parse_time(args.since) if args.since else cutoff.replace(hour=0, minute=0, second=0, microsecond=0) - timedelta(days=6)
        if since > cutoff:
            raise ValueError("Recent cohort start must not be later than cutoff")
        if any(not re.fullmatch(r"[A-Za-z0-9_-]{1,100}", value) for value in args.focus_movies):
            raise ValueError("Focus movie IDs must use letters, numbers, underscore or hyphen")
        rows = query_rows(args.mysql_defaults_file, cutoff) if args.mysql else json.loads(args.input_json.read_bytes())
        if not isinstance(rows, list) or any(not isinstance(row, dict) for row in rows):
            raise ValueError("Expected a list of private task rows")
        report = summarize(rows, cutoff=cutoff, since=since, focus_movies=tuple(args.focus_movies))
        encoded = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
        if args.output:
            args.output.write_text(encoded, encoding="utf-8")
        else:
            print(encoded, end="")
        return 0
    except (OSError, ValueError, TypeError, KeyError, RuntimeError):
        print("Failure census could not complete; raw task, account and MySQL values are suppressed.", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
