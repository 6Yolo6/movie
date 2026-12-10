"""Patch the frozen Quark upstream with a QQ-only, account-bound execution lane.

This module contains no credentials. Patching happens inside a fixed-image build;
only the original two source fingerprints are accepted. Runtime requests cannot
change account order, execute stored schedules, notify or persist configuration.
"""
import argparse
import ast
import contextlib
import copy
from dataclasses import dataclass
import hashlib
import io
import json
import os
from pathlib import Path
import re


ROUTING_VERSION = 1
EXECUTION_SCOPE = "QQ_TEMPORARY"
DEFAULT_TEMP_ROOT = "/GYing QQ Temp"
ACCOUNT_ENV = "GYING_QUARK_ACCOUNT_ID"
BASE_IMAGE = "sha256:4d97439c0cd095c5fb8ef7133ca4726c8a3f996fa319f8c049180270b61c29be"
FROZEN_RUN_SHA256 = "8863c4d1ef3a768291d7be28ebbafbd83920219bc4d25a08933c39abab21f0b7"
FROZEN_SCRIPT_SHA256 = "5d6d5a713ab6f38d374396b881002eb5bac341377ed38a815a5a41fca90e749c"
PREVIOUS_SCRIPT_SHA256 = "8fc1d67961591c17fd2584e66b5d0887556ae26cfd8529848390eb6b8f74b488"
MAX_CONFIG_BYTES = 5 * 1024 * 1024
MAX_REQUEST_BYTES = 32 * 1024
OWNER_PATTERN = re.compile(r"[a-f0-9]{64}\Z")
UID_PATTERN = re.compile(r"(?:^|;) *__uid *=([^;]*)")
UID_VALUE_PATTERN = re.compile(r"[\x21\x23-\x2B\x2D-\x3A\x3C-\x5B\x5D-\x7E]{1,256}\Z")
REQUEST_FIELDS = {"execution_scope", "quark_account_id", "tasklist"}
TASK_FIELDS = {
    "origin", "quark_account_id", "targetPath", "taskname", "shareurl", "savepath",
    "pattern", "replace", "update_subdir", "ignore_extension",
}


class RoutingError(ValueError):
    """Safe machine-readable reason; never include a Cookie, UID or input body."""

    def __init__(self, code):
        self.code = code
        super().__init__(code)


def require(condition, code):
    if not condition:
        raise RoutingError(code)


def execution_capabilities():
    return {"qq_account_routing": True, "qq_account_routing_version": ROUTING_VERSION}


def account_id(cookie):
    require(isinstance(cookie, str) and 0 < len(cookie) <= 16384
            and not any(ord(char) < 32 or ord(char) == 127 for char in cookie),
            "QUARK_ACCOUNT_ID_UNAVAILABLE")
    # Cookie identity is opaque: preserve +, /, = and % instead of form/URL decoding.
    # Count empty and malformed UID fields too, so an invalid duplicate cannot be hidden.
    values = UID_PATTERN.findall(cookie)
    require(len(values) == 1, "QUARK_ACCOUNT_ID_UNAVAILABLE")
    identity = values[0].strip(" ")
    require(UID_VALUE_PATTERN.fullmatch(identity) is not None, "QUARK_ACCOUNT_ID_UNAVAILABLE")
    return hashlib.sha256(identity.encode("utf-8")).hexdigest()


def resolve_account(cookies, owner):
    require(isinstance(owner, str) and OWNER_PATTERN.fullmatch(owner), "QQ_ACCOUNT_ID_INVALID")
    require(isinstance(cookies, list) and 1 <= len(cookies) <= 10, "QUARK_ACCOUNT_CONFIG_INVALID")
    matches = []
    for index, cookie in enumerate(cookies):
        try:
            found = account_id(cookie)
        except RoutingError:
            continue
        if found == owner:
            matches.append((index, cookie))
    require(bool(matches), "QUARK_ACCOUNT_NOT_FOUND")
    require(len(matches) == 1, "QUARK_ACCOUNT_AMBIGUOUS")
    return matches[0]


def temporary_root(environment=None):
    environment = os.environ if environment is None else environment
    root = environment.get("GYING_QUARK_QQ_TEMP_ROOT", DEFAULT_TEMP_ROOT)
    require(isinstance(root, str) and root.startswith("/") and 1 < len(root) <= 250
            and root == root.strip() and not root.endswith("/")
            and not any(token in root for token in ("//", "\\", "%"))
            and not any(ord(char) < 32 or ord(char) == 127 for char in root), "QQ_TEMP_ROOT_INVALID")
    segments = root[1:].split("/")
    require(all(part and part == part.strip() and part not in (".", "..")
                and part.lower() not in {"mv", "tv", "ac", "gying resource hub", "磁力种子"}
                for part in segments), "QQ_TEMP_ROOT_INVALID")
    return root


def validate_tasklist(tasklist, owner, root=None):
    require(isinstance(owner, str) and OWNER_PATTERN.fullmatch(owner), "QQ_ACCOUNT_ID_INVALID")
    require(isinstance(tasklist, list) and len(tasklist) == 1, "QQ_SINGLE_TASK_REQUIRED")
    task = tasklist[0]
    require(isinstance(task, dict) and set(task) <= TASK_FIELDS, "QQ_TASK_FIELDS_INVALID")
    require(task.get("origin") == "QQ_BOT" and task.get("quark_account_id") == owner,
            "QQ_TASK_ACCOUNT_MISMATCH")
    root = temporary_root() if root is None else temporary_root({"GYING_QUARK_QQ_TEMP_ROOT": root})
    path = task.get("savepath")
    require(isinstance(path, str) and path == task.get("targetPath")
            and re.fullmatch(re.escape(root) + r"/quark-[1-9][0-9]{0,18}", path)
            and int(path.rsplit("quark-", 1)[1]) <= 9223372036854775807, "QQ_TEMP_PATH_INVALID")
    for name in ("taskname", "shareurl"):
        require(isinstance(task.get(name), str) and 0 < len(task[name]) <= 2048
                and not any(ord(char) < 32 or ord(char) == 127 for char in task[name]), "QQ_TASK_INVALID")
    for name in ("pattern", "replace", "update_subdir"):
        if name in task:
            require(isinstance(task[name], str) and len(task[name]) <= 2048, "QQ_TASK_INVALID")
    if "ignore_extension" in task:
        require(isinstance(task["ignore_extension"], bool), "QQ_TASK_INVALID")
    try:
        encoded = json.dumps(tasklist, ensure_ascii=False, allow_nan=False).encode("utf-8")
    except (TypeError, ValueError):
        raise RoutingError("QQ_TASK_INVALID") from None
    require(len(encoded) <= MAX_REQUEST_BYTES, "QQ_REQUEST_TOO_LARGE")
    return copy.deepcopy(tasklist)


@dataclass(frozen=True)
class QqExecution:
    owner: str
    tasklist: list


def parse_qq_request(body, config):
    """Return None for the original protocol; new routing fields are fail-closed."""
    if not isinstance(body, dict):
        return None
    nested_owner = isinstance(body.get("tasklist"), list) and any(
        isinstance(task, dict) and "quark_account_id" in task for task in body["tasklist"])
    if not nested_owner and not any(name in body for name in ("execution_scope", "quark_account_id")):
        return None
    require(set(body) <= REQUEST_FIELDS and body.get("execution_scope") == EXECUTION_SCOPE,
            "QQ_EXECUTION_SCOPE_INVALID")
    owner = body.get("quark_account_id")
    require(isinstance(config, dict), "QUARK_ACCOUNT_CONFIG_INVALID")
    tasklist = validate_tasklist(body.get("tasklist"), owner)
    resolve_account(config.get("cookie"), owner)
    return QqExecution(owner, tasklist)


def child_environment(environment, execution):
    result = dict(environment)
    # The reserved routing variable is accepted only from a validated request.
    result.pop(ACCOUNT_ENV, None)
    if execution is not None:
        for name in ("QUARK_TEST", "COOKIE", "PUSH_CONFIG", "TASKLIST", "QUARK_COOKIE", "quark_cookie"):
            result.pop(name, None)
        result[ACCOUNT_ENV] = execution.owner
    return result


def _unique_pairs(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "QUARK_CONFIG_INVALID")
        result[key] = value
    return result


def _read_config(path):
    path = Path(path)
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= MAX_CONFIG_BYTES,
            "QUARK_CONFIG_UNAVAILABLE")
    try:
        data = json.loads(path.read_bytes().decode("utf-8-sig"), object_pairs_hook=_unique_pairs)
    except (UnicodeError, json.JSONDecodeError):
        raise RoutingError("QUARK_CONFIG_INVALID") from None
    require(isinstance(data, dict), "QUARK_CONFIG_INVALID")
    return data


def execute_qq_lane(config_path, owner, tasklist_json, namespace):
    """Run only the selected QQ task in its dedicated process; never persist config."""
    require(os.environ.get("QUARK_TEST", "").lower() != "true", "QQ_TEST_MODE_FORBIDDEN")
    require(isinstance(tasklist_json, str) and 0 < len(tasklist_json.encode("utf-8")) <= MAX_REQUEST_BYTES,
            "QQ_SINGLE_TASK_REQUIRED")
    try:
        values = json.loads(tasklist_json, object_pairs_hook=_unique_pairs)
    except (UnicodeError, json.JSONDecodeError):
        raise RoutingError("QQ_TASK_INVALID") from None
    tasks = validate_tasklist(values, owner)
    config = _read_config(config_path)
    index, cookie = resolve_account(config.get("cookie"), owner)
    config = copy.deepcopy(config)
    config["tasklist"] = copy.deepcopy(tasks)
    config["plugins"] = {}
    config["push_config"] = {}
    originals = {name: namespace.get(name) for name in ("Config", "CONFIG_DATA", "NOTIFYS", "send_ql_notify", "do_sign")}
    original_config = namespace["Config"]

    class QqConfig(original_config):
        @staticmethod
        def load_plugins(*args, **kwargs):
            # Plugins can enqueue unrelated tasks or publish; none run in this lane.
            return {}, {}, {}

        @staticmethod
        def write_json(*args, **kwargs):
            raise RoutingError("QQ_CONFIG_WRITE_FORBIDDEN")

    def forbidden_notification(*args, **kwargs):
        raise RoutingError("QQ_NOTIFICATION_FORBIDDEN")

    def forbidden_sign(*args, **kwargs):
        raise RoutingError("QQ_SIGN_FORBIDDEN")

    try:
        namespace.update(Config=QqConfig, CONFIG_DATA=config, NOTIFYS=[],
                         send_ql_notify=forbidden_notification, do_sign=forbidden_sign)
        account = namespace["Quark"](cookie, index)
        try:
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                ready = namespace["verify_account"](account)
        except Exception:
            print("GYING_QQ_TRANSFER_NOT_STARTED account_bound=true")
            raise RoutingError("QUARK_ACCOUNT_VALIDATION_UNAVAILABLE") from None
        if ready is not True or not account.is_active:
            print("GYING_QQ_TRANSFER_NOT_STARTED account_bound=true")
            raise RoutingError("QUARK_ACCOUNT_NOT_READY")
        # Upstream do_save prints nickname. Use a fixed label in this execution lane.
        account.nickname = "QQ temporary account"
        print("GYING_QQ_TRANSFER_START account_bound=true")
        namespace["do_save"](account, copy.deepcopy(tasks))
        print("GYING_QQ_TRANSFER_COMPLETE account_bound=true")
    except RoutingError:
        raise
    except Exception:
        raise RoutingError("QQ_EXECUTION_FAILED") from None
    finally:
        for name, value in originals.items():
            namespace[name] = value


RUN_REPLACEMENTS = (
    (
        "from quark_auto_save import Quark, Config, MagicRename\n",
        "from quark_auto_save import Quark, Config, MagicRename\n"
        "from quark_account_routing import (RoutingError, parse_qq_request,\n"
        "                                   child_environment, execution_capabilities)\n",
    ),
    (
        '# 处理运行脚本请求\n@app.route("/run_script_now", methods=["POST"])\n',
        '# GYING QQ account routing v1: capability reads never execute a task.\n'
        '@app.route("/get_execution_capabilities", methods=["GET"])\n'
        'def get_execution_capabilities():\n'
        '    if not is_login():\n'
        '        return jsonify({"success": False, "message": "未登录"}), 401\n'
        '    return jsonify({"success": True, "data": execution_capabilities()})\n\n\n'
        '# 处理运行脚本请求\n@app.route("/run_script_now", methods=["POST"])\n',
    ),
    (
        '    tasklist = request.json.get("tasklist", [])\n'
        '    command = [PYTHON_PATH, "-u", SCRIPT_PATH, CONFIG_PATH]\n',
        '    try:\n'
        '        qq_execution = parse_qq_request(request.get_json(silent=True), config_data)\n'
        '    except RoutingError as error:\n'
        '        return jsonify({"success": False, "message": error.code}), 400\n'
        '    tasklist = qq_execution.tasklist if qq_execution else request.json.get("tasklist", [])\n'
        '    command = [PYTHON_PATH, "-u", SCRIPT_PATH, CONFIG_PATH]\n',
    ),
    (
        '        process_env = os.environ.copy()\n',
        '        process_env = child_environment(os.environ, qq_execution)\n',
    ),
)

PREVIOUS_SCRIPT_REPLACEMENTS = (
    (
        'from natsort import natsorted\n',
        'from natsort import natsorted\n'
        'from quark_account_routing import RoutingError, execute_qq_lane, ACCOUNT_ENV\n',
    ),
    (
        '    config_path = sys.argv[1] if len(sys.argv) > 1 else "quark_config.json"\n'
        '    # 推送测试\n',
        '    config_path = sys.argv[1] if len(sys.argv) > 1 else "quark_config.json"\n'
        '    # GYING QQ account routing v1 returns before tests, schedules and config writes.\n'
        '    if ACCOUNT_ENV in os.environ:\n'
        '        try:\n'
        '            execute_qq_lane(config_path, os.environ.get(ACCOUNT_ENV),\n'
        '                            os.environ.get("TASKLIST"), globals())\n'
        '        except RoutingError as error:\n'
        '            print("GYING_QQ_TRANSFER_ERROR code=" + error.code)\n'
        '            raise SystemExit(2) from None\n'
        '        return\n'
        '    # 推送测试\n',
    ),
)


SCRIPT_REPLACEMENTS = (
    PREVIOUS_SCRIPT_REPLACEMENTS[0],
    (
        'def main():\n    global CONFIG_DATA\n',
        'def main():\n    global CONFIG_DATA\n'
        '    # The QQ lane returns before legacy banners, tests, schedules or config writes.\n'
        '    if ACCOUNT_ENV in os.environ:\n'
        '        config_path = sys.argv[1] if len(sys.argv) > 1 else "quark_config.json"\n'
        '        try:\n'
        '            execute_qq_lane(config_path, os.environ.get(ACCOUNT_ENV),\n'
        '                            os.environ.get("TASKLIST"), globals())\n'
        '        except RoutingError as error:\n'
        '            print("GYING_QQ_TRANSFER_ERROR code=" + error.code)\n'
        '            raise SystemExit(2) from None\n'
        '        return\n',
    ),
)


def _patch_source(source, expected_sha256, replacements):
    require(isinstance(source, str), "UPSTREAM_SOURCE_INVALID")
    original_hash = hashlib.sha256(source.encode("utf-8")).hexdigest()
    if original_hash == expected_sha256:
        changed = source
        for old, new in replacements:
            require(changed.count(old) == 1 and changed.count(new) == 0, "UPSTREAM_PATCH_ANCHOR_AMBIGUOUS")
            changed = changed.replace(old, new, 1)
        ast.parse(changed)
        return changed
    restored = source
    for old, new in reversed(replacements):
        require(restored.count(new) == 1, "UPSTREAM_SOURCE_FINGERPRINT_MISMATCH")
        restored = restored.replace(new, old, 1)
    require(hashlib.sha256(restored.encode("utf-8")).hexdigest() == expected_sha256,
            "UPSTREAM_SOURCE_FINGERPRINT_MISMATCH")
    ast.parse(source)
    return source


def patch_run_source(source):
    return _patch_source(source, FROZEN_RUN_SHA256, RUN_REPLACEMENTS)


def patch_script_source(source):
    # Upgrade only the exact previously deployed QQ patch, first proving its frozen origin.
    if isinstance(source, str) and hashlib.sha256(source.encode("utf-8")).hexdigest() == PREVIOUS_SCRIPT_SHA256:
        restored = source
        for old, new in reversed(PREVIOUS_SCRIPT_REPLACEMENTS):
            require(restored.count(new) == 1, "UPSTREAM_SOURCE_FINGERPRINT_MISMATCH")
            restored = restored.replace(new, old, 1)
        require(hashlib.sha256(restored.encode("utf-8")).hexdigest() == FROZEN_SCRIPT_SHA256,
                "UPSTREAM_SOURCE_FINGERPRINT_MISMATCH")
        source = restored
    return _patch_source(source, FROZEN_SCRIPT_SHA256, SCRIPT_REPLACEMENTS)


def patch_files(run_path, script_path):
    """Build-time operation only: validate both sources before editing either file."""
    paths = (Path(run_path), Path(script_path))
    for path in paths:
        require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 1024 * 1024,
                "UPSTREAM_SOURCE_UNAVAILABLE")
    originals = [path.read_bytes() for path in paths]
    decoded = [value.decode("utf-8") for value in originals]
    patched = [patch_run_source(decoded[0]).encode("utf-8"), patch_script_source(decoded[1]).encode("utf-8")]
    require(all(path.read_bytes() == data for path, data in zip(paths, originals)), "UPSTREAM_SOURCE_CHANGED")
    for path, old, new in zip(paths, originals, patched):
        if old != new:
            path.write_bytes(new)
    return {str(path): {"beforeSha256": hashlib.sha256(old).hexdigest(),
                        "afterSha256": hashlib.sha256(new).hexdigest(), "changed": old != new}
            for path, old, new in zip(paths, originals, patched)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--patch", action="store_true", help="Patch a fixed-image build filesystem, never running tasks")
    parser.add_argument("--run-source", type=Path, default=Path("/app/app/run.py"))
    parser.add_argument("--script-source", type=Path, default=Path("/app/quark_auto_save.py"))
    args = parser.parse_args()
    require(args.patch, "BUILD_PATCH_OPERATION_REQUIRED")
    report = patch_files(args.run_source, args.script_source)
    print(json.dumps({"qq_account_routing_version": ROUTING_VERSION, "sources": report,
                      "tasksExecuted": 0, "configurationWrites": 0}, ensure_ascii=False))


if __name__ == "__main__":
    try:
        main()
    except RoutingError as error:
        print(json.dumps({"stopped": True, "reason": error.code}))
        raise SystemExit(1) from None
