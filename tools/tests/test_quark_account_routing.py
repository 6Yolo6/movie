import contextlib
import copy
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import types
import unittest
from unittest.mock import patch


PATH = Path(__file__).resolve().parents[1] / "maintenance/quark_account_routing.py"
SPEC = importlib.util.spec_from_file_location("quark_account_routing", PATH)
ROUTING = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = ROUTING
SPEC.loader.exec_module(ROUTING)
COOKIE_A = "__uid=account-a; session=synthetic-first"
COOKIE_B = "__uid=account-b; session=synthetic-second"
OWNER_A = ROUTING.account_id(COOKIE_A)
OWNER_B = ROUTING.account_id(COOKIE_B)


def task(owner=OWNER_B):
    path = "/GYing QQ Temp/quark-17"
    return {"origin": "QQ_BOT", "quark_account_id": owner, "targetPath": path,
            "savepath": path, "taskname": "QQ fixture", "shareurl": "https://pan.quark.cn/s/fixture",
            "pattern": ".*", "replace": "", "update_subdir": ".*", "ignore_extension": False}


def request(owner=OWNER_B):
    return {"execution_scope": "QQ_TEMPORARY", "quark_account_id": owner, "tasklist": [task(owner)]}


def run_fixture():
    return '''from quark_auto_save import Quark, Config, MagicRename
# 处理运行脚本请求
@app.route("/run_script_now", methods=["POST"])
def run_script_now():
    if not is_login():
        return jsonify({"success": False, "message": "未登录"})
    tasklist = request.json.get("tasklist", [])
    command = [PYTHON_PATH, "-u", SCRIPT_PATH, CONFIG_PATH]
    def generate_output():
        process_env = os.environ.copy()
        process_env["PYTHONIOENCODING"] = "utf-8"
        if request.json.get("quark_test"):
            process_env["QUARK_TEST"] = "true"
        if tasklist:
            process_env["TASKLIST"] = json.dumps(tasklist, ensure_ascii=False)
        process = subprocess.Popen(command, env=process_env)
        yield "started"
    return Response(stream_with_context(generate_output()), content_type="text/event-stream")
'''


def script_fixture():
    return '''from natsort import natsorted
def main():
    global CONFIG_DATA
    config_path = sys.argv[1] if len(sys.argv) > 1 else "quark_config.json"
    # 推送测试
    if os.environ.get("QUARK_TEST", "").lower() == "true":
        legacy_test()
        return
    legacy_schedule()
    send_ql_notify("fixture", "legacy")
    Config.write_json(config_path, CONFIG_DATA)
'''


class AccountAndRequestTests(unittest.TestCase):
    def test_owner_is_uid_hash_and_survives_session_refresh_and_reordering(self):
        self.assertEqual(OWNER_A, hashlib.sha256(b"account-a").hexdigest())
        self.assertEqual(ROUTING.account_id("session=new; __uid=account-a; other=value"), OWNER_A)
        self.assertEqual(ROUTING.resolve_account([COOKIE_A, COOKIE_B], OWNER_B), (1, COOKIE_B))
        self.assertEqual(ROUTING.resolve_account([COOKIE_B, COOKIE_A], OWNER_B), (0, COOKIE_B))

    def test_rfc6265_uid_values_preserve_opaque_cookie_punctuation(self):
        values = ("owner+fixture", "owner/fixture=", "owner%2Bfixture", "owner+/=%fixture",
                  "!#$%&'()*+-./:<=>?@[]^_`{|}~", "x", "x" * 256)
        for identity in values:
            with self.subTest(identity=identity):
                cookie = "session=fixture; __uid=" + identity + "; another=value"
                owner = hashlib.sha256(identity.encode("utf-8")).hexdigest()
                self.assertEqual(ROUTING.account_id(cookie), owner)
                self.assertEqual(ROUTING.resolve_account([COOKIE_A, cookie], owner), (1, cookie))

    def test_uid_strips_only_ascii_spaces_and_never_decodes_plus_or_percent(self):
        opaque = "owner+/=%2Bfixture"
        cookie = "session=fixture;   __uid   =  " + opaque + "   ; another=value"
        self.assertEqual(ROUTING.account_id(cookie), hashlib.sha256(opaque.encode("utf-8")).hexdigest())
        self.assertNotEqual(ROUTING.account_id("__uid=owner%2Bfixture"),
                            ROUTING.account_id("__uid=owner+fixture"))

    def test_invalid_or_overlong_uid_cookie_octets_are_rejected(self):
        invalid = ("", "   ", "x" * 257, 'owner"fixture', "owner,fixture", "owner\\fixture",
                   "owner fixture", "owner\tfixture", "owner\rfixture", "owner\nfixture",
                   "owner" + chr(127), "owner" + chr(0), "owner\u00a0fixture", "owner\u200bfixture",
                   "owner电影", "owner＋fixture")
        for identity in invalid:
            with self.subTest(identity=repr(identity)), self.assertRaises(ROUTING.RoutingError):
                ROUTING.account_id("__uid=" + identity + "; session=fixture")

    def test_duplicate_uid_fields_are_rejected_even_when_one_value_is_empty_or_malformed(self):
        cases = ("__uid=account-a; __uid=account-a", "__uid=; __uid=account-a",
                 "__uid=account-a; __uid=", '__uid="invalid"; __uid=account-a',
                 "__uid=account-a; __uid=bad value", "__uid=account-a;  __uid = account-b")
        for cookie in cases:
            with self.subTest(cookie=cookie), self.assertRaises(ROUTING.RoutingError):
                ROUTING.account_id(cookie)

    def test_whole_cookie_length_and_control_character_limits_apply_outside_the_uid(self):
        prefix = "__uid=account-a; session="
        maximum = prefix + "x" * (16384 - len(prefix))
        self.assertEqual(ROUTING.account_id(maximum), OWNER_A)
        with self.assertRaises(ROUTING.RoutingError):
            ROUTING.account_id(maximum + "x")
        for character in (chr(value) for value in (*range(32), 127)):
            with self.subTest(character=ord(character)), self.assertRaises(ROUTING.RoutingError):
                ROUTING.account_id("__uid=account-a; session=bad" + character + "value")

    def test_missing_ambiguous_or_invalid_account_is_rejected(self):
        cases = [([COOKIE_A], OWNER_B), ([COOKIE_B, COOKIE_B], OWNER_B),
                 ([COOKIE_B, "__uid=account-b; session=refreshed"], OWNER_B),
                 (["__uid=account-b; __uid=account-b"], OWNER_B), ([COOKIE_A], "0" * 63),
                 ([], OWNER_A), ("string-cookie-config", OWNER_A)]
        for cookies, owner in cases:
            with self.subTest(cookies=cookies), self.assertRaises(ROUTING.RoutingError):
                ROUTING.resolve_account(cookies, owner)

    def test_legacy_request_keeps_original_protocol(self):
        for body in (None, {}, {"tasklist": []}, {"tasklist": [{"origin": "QQ_BOT"}]}, {"quark_test": True}):
            self.assertIsNone(ROUTING.parse_qq_request(body, {}))

    def test_valid_qq_request_binds_the_same_owner_and_copies_task(self):
        body = request()
        before = copy.deepcopy(body)
        execution = ROUTING.parse_qq_request(body, {"cookie": [COOKIE_A, COOKIE_B]})
        self.assertEqual(execution.owner, OWNER_B)
        self.assertEqual(execution.tasklist, body["tasklist"])
        execution.tasklist[0]["taskname"] = "changed only in copy"
        self.assertEqual(body, before)

    def test_unknown_scope_or_mixed_protocol_cannot_reach_legacy_execution(self):
        for mutate in (
            lambda body: body.update(execution_scope="PERMANENT"),
            lambda body: body.update(quark_test=True),
            lambda body: body.update(cookie=[COOKIE_B]),
            lambda body: body.update(push_config={}),
            lambda body: body.pop("execution_scope"),
            lambda body: body.pop("quark_account_id"),
            lambda body: body.update(quark_account_id=""),
            lambda body: body.update(quark_account_id=OWNER_B.upper()),
        ):
            body = request()
            mutate(body)
            with self.subTest(body=body), self.assertRaises(ROUTING.RoutingError):
                ROUTING.parse_qq_request(body, {"cookie": [COOKIE_A, COOKIE_B]})

    def test_one_qq_task_is_required_and_historical_controls_are_rejected(self):
        for tasklist in (None, [], [task(), task()], [{**task(), "origin": "RESOURCE_HUB"}],
                         [{**task(), "quark_account_id": OWNER_A}], [{**task(), "runweek": []}],
                         [{**task(), "enddate": "2099-01-01"}], [{**task(), "addition": {"plugin": True}}]):
            with self.subTest(tasklist=tasklist), self.assertRaises(ROUTING.RoutingError):
                ROUTING.validate_tasklist(tasklist, OWNER_B)

    def test_exact_temporary_task_path_is_required(self):
        for path in ("/GYing QQ Temp", "/GYing QQ Temp/quark-0", "/GYing QQ Temp/quark-01",
                     "/GYing QQ Temp/quark-17/child", "/GYing QQ Temp//quark-17",
                     "/GYing QQ Temp/../quark-17", "/GYing QQ Temp/quark-17 ",
                     "/GYing QQ Temp/quark-9223372036854775808", "/GYing Resource Hub/quark-17",
                     "/GYing QQ Temp%2Fquark-17", "/GYing QQ Temp\\quark-17"):
            value = {**task(), "savepath": path, "targetPath": path}
            with self.subTest(path=path), self.assertRaises(ROUTING.RoutingError):
                ROUTING.validate_tasklist([value], OWNER_B)
        value = {**task(), "targetPath": "/GYing QQ Temp/quark-18"}
        with self.assertRaises(ROUTING.RoutingError):
            ROUTING.validate_tasklist([value], OWNER_B)

    def test_request_cannot_choose_another_root(self):
        body = request()
        body["temp_root"] = "/archive"
        with self.assertRaises(ROUTING.RoutingError):
            ROUTING.parse_qq_request(body, {"cookie": [COOKIE_B]})
        valid = {**task(), "savepath": "/Configured QQ/quark-17", "targetPath": "/Configured QQ/quark-17"}
        with patch.dict(os.environ, {"GYING_QUARK_QQ_TEMP_ROOT": "/Configured QQ"}):
            self.assertEqual(ROUTING.validate_tasklist([valid], OWNER_B), [valid])
        for root in ("/", "/GYing Resource Hub", "/QQ/..", "/QQ//root", "/QQ\\root", "/QQ%2Froot"):
            with self.subTest(root=root), self.assertRaises(ROUTING.RoutingError):
                ROUTING.temporary_root({"GYING_QUARK_QQ_TEMP_ROOT": root})

    def test_invalid_or_large_task_fields_are_rejected(self):
        for fields in ({"taskname": ""}, {"shareurl": "line\nbreak"}, {"pattern": []},
                       {"taskname": "x" * 2049}, {"ignore_extension": "false"}):
            with self.subTest(fields=fields), self.assertRaises(ROUTING.RoutingError):
                ROUTING.validate_tasklist([{**task(), **fields}], OWNER_B)

    def test_child_env_is_scoped_and_never_overwrites_parent_environment(self):
        parent = {"EXAMPLE": "keep", "QUARK_TEST": "true", "COOKIE": "do-not-use", "TASKLIST": "old",
                  "PUSH_CONFIG": "do-not-notify", "QUARK_COOKIE": "do-not-use", "GYING_QUARK_ACCOUNT_ID": "inherited"}
        before = dict(parent)
        execution = ROUTING.QqExecution(OWNER_B, [task()])
        routed = ROUTING.child_environment(parent, execution)
        self.assertEqual(routed, {"EXAMPLE": "keep", "GYING_QUARK_ACCOUNT_ID": OWNER_B})
        self.assertEqual(parent, before)
        legacy = ROUTING.child_environment(parent, None)
        self.assertEqual(legacy, {key: value for key, value in parent.items() if key != ROUTING.ACCOUNT_ENV})


class ExecutionLaneTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / "quark_config.json"
        self.config = {"cookie": [COOKIE_A, COOKIE_B], "tasklist": [{"runweek": []}] * 1364,
                       "plugins": {"external": {"enabled": True}}, "push_config": {"enabled": True}}
        self.path.write_text(json.dumps(self.config), encoding="utf-8")
        self.original_bytes = self.path.read_bytes()
        self.calls = []
        self.ready = True
        calls = self.calls
        test = self

        class FakeQuark:
            def __init__(self, cookie, index):
                self.cookie, self.index = cookie, index
                self.is_active = False
                self.nickname = "private fixture nickname"
                calls.append(("create", cookie, index))

        class FakeConfig:
            @staticmethod
            def load_plugins(*args, **kwargs):
                calls.append(("forbidden-real-plugin",))
                raise AssertionError("real plugin loaded")

            @staticmethod
            def write_json(*args, **kwargs):
                calls.append(("forbidden-real-config-write",))
                raise AssertionError("configuration persisted")

        def verify(account):
            calls.append(("verify", account.cookie))
            account.is_active = test.ready
            print("private fixture nickname")
            return test.ready

        def do_save(account, tasks):
            calls.append(("save", account.cookie, copy.deepcopy(tasks), account.nickname))
            self.assertEqual(self.namespace["Config"].load_plugins({"external": True}), ({}, {}, {}))
            self.assertEqual(len(self.namespace["CONFIG_DATA"]["tasklist"]), 1)
            self.assertEqual(self.namespace["CONFIG_DATA"]["plugins"], {})
            self.assertEqual(self.namespace["CONFIG_DATA"]["push_config"], {})

        def external_action(*args, **kwargs):
            calls.append(("forbidden-external-action",))
            raise AssertionError("external notification or sign")

        self.namespace = {"Quark": FakeQuark, "Config": FakeConfig, "CONFIG_DATA": self.config,
                          "NOTIFYS": ["historical"], "verify_account": verify, "do_save": do_save,
                          "send_ql_notify": external_action, "do_sign": external_action}
        self.originals = {key: value for key, value in self.namespace.items()}
        self.environment = patch.dict(os.environ, {"GYING_QUARK_ACCOUNT_ID": OWNER_B}, clear=True)
        self.environment.start()
        self.addCleanup(self.environment.stop)

    def run_lane(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            ROUTING.execute_qq_lane(self.path, OWNER_B, json.dumps([task()]), self.namespace)
        return output.getvalue()

    def test_planned_save_never_enters_do_save_and_suppresses_private_provider_output(self):
        drive = DriveFixture()
        def create(cookie, index):
            self.assertEqual((cookie, index), (COOKIE_B, 1))
            drive.cookie = cookie
            return drive
        self.namespace["Quark"] = create
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
            ROUTING.execute_qq_lane(self.path, OWNER_B, json.dumps([drive.task]), self.namespace)
        self.assertEqual(output.getvalue(), "GYING_QQ_TRANSFER_START account_bound=true\n"
                         "GYING_QQ_TRANSFER_COMPLETE account_bound=true\n")
        self.assertEqual(drive.saved, [["image"], ["caption", "video"]])
        self.assertEqual(self.calls, [("verify", COOKIE_B)])
        self.assertEqual(self.path.read_bytes(), self.original_bytes)

    def test_only_selected_account_runs_without_persisting_notifying_or_loading_plugins(self):
        output = self.run_lane()
        self.assertIn("GYING_QQ_TRANSFER_COMPLETE", output)
        self.assertNotIn("private fixture nickname", output)
        self.assertEqual(self.calls[0], ("create", COOKIE_B, 1))
        self.assertEqual([call[0] for call in self.calls], ["create", "verify", "save"])
        self.assertEqual(self.calls[-1][-1], "QQ temporary account")
        self.assertEqual(self.path.read_bytes(), self.original_bytes)
        for key, original in self.originals.items():
            self.assertIs(self.namespace[key], original)

    def test_complete_marker_is_emitted_only_after_do_save_returns(self):
        output = io.StringIO()
        def fail_save(account, tasks):
            self.assertNotIn("GYING_QQ_TRANSFER_COMPLETE", output.getvalue())
            raise RuntimeError("synthetic failure")
        self.namespace["do_save"] = fail_save
        with contextlib.redirect_stdout(output), self.assertRaisesRegex(ROUTING.RoutingError, "QQ_EXECUTION_FAILED"):
            ROUTING.execute_qq_lane(self.path, OWNER_B, json.dumps([task()]), self.namespace)
        self.assertIn("GYING_QQ_TRANSFER_START", output.getvalue())
        self.assertNotIn("GYING_QQ_TRANSFER_COMPLETE", output.getvalue())
        self.assertNotIn("GYING_QQ_TRANSFER_NOT_STARTED", output.getvalue())

    def test_cookie_reordering_preserves_owner_selection(self):
        self.config["cookie"].reverse()
        self.path.write_text(json.dumps(self.config), encoding="utf-8")
        self.run_lane()
        self.assertEqual(self.calls[0], ("create", COOKIE_B, 0))

    def test_not_ready_stops_before_any_transfer_without_falling_back_to_primary(self):
        self.ready = False
        output = io.StringIO()
        with contextlib.redirect_stdout(output), self.assertRaisesRegex(ROUTING.RoutingError, "QUARK_ACCOUNT_NOT_READY"):
            ROUTING.execute_qq_lane(self.path, OWNER_B, json.dumps([task()]), self.namespace)
        self.assertEqual(output.getvalue(), "GYING_QQ_TRANSFER_NOT_STARTED account_bound=true\n")
        self.assertEqual([call[0] for call in self.calls], ["create", "verify"])
        self.assertEqual(self.path.read_bytes(), self.original_bytes)

    def test_verification_exception_stops_without_transfer_or_completed_marker(self):
        def unavailable(account):
            raise OSError("synthetic network unavailable")
        self.namespace["verify_account"] = unavailable
        output = io.StringIO()
        with contextlib.redirect_stdout(output), self.assertRaisesRegex(ROUTING.RoutingError, "QUARK_ACCOUNT_VALIDATION_UNAVAILABLE"):
            ROUTING.execute_qq_lane(self.path, OWNER_B, json.dumps([task()]), self.namespace)
        self.assertEqual([call[0] for call in self.calls], ["create"])
        self.assertEqual(output.getvalue(), "GYING_QQ_TRANSFER_NOT_STARTED account_bound=true\n")

    def test_ready_result_without_active_account_is_still_a_prewrite_rejection(self):
        def inactive(account):
            print("private fixture account output")
            return True
        self.namespace["verify_account"] = inactive
        output = io.StringIO()
        with contextlib.redirect_stdout(output), self.assertRaisesRegex(ROUTING.RoutingError, "QUARK_ACCOUNT_NOT_READY"):
            ROUTING.execute_qq_lane(self.path, OWNER_B, json.dumps([task()]), self.namespace)
        self.assertEqual(output.getvalue(), "GYING_QQ_TRANSFER_NOT_STARTED account_bound=true\n")
        self.assertEqual([call[0] for call in self.calls], ["create"])

    def test_owner_removed_between_http_validation_and_execution_is_rejected(self):
        self.config["cookie"] = [COOKIE_A]
        self.path.write_text(json.dumps(self.config), encoding="utf-8")
        with self.assertRaisesRegex(ROUTING.RoutingError, "QUARK_ACCOUNT_NOT_FOUND"):
            self.run_lane()
        self.assertEqual(self.calls, [])

    def test_test_mode_or_bad_task_json_never_executes_upstream_test(self):
        os.environ["QUARK_TEST"] = "true"
        with self.assertRaisesRegex(ROUTING.RoutingError, "QQ_TEST_MODE_FORBIDDEN"):
            self.run_lane()
        os.environ.pop("QUARK_TEST")
        for value in (None, "", "{", "[]", json.dumps([task(), task()])):
            with self.subTest(value=value), self.assertRaises(ROUTING.RoutingError):
                ROUTING.execute_qq_lane(self.path, OWNER_B, value, self.namespace)
        self.assertEqual(self.calls, [])

    def test_duplicate_config_keys_are_refused_before_network_or_transfer(self):
        self.path.write_text('{"cookie":[],"cookie":[]}', encoding="utf-8")
        with self.assertRaisesRegex(ROUTING.RoutingError, "QUARK_CONFIG_INVALID"):
            self.run_lane()
        self.assertEqual(self.calls, [])

    def test_attempted_notification_sign_or_config_write_is_blocked(self):
        for action, code in (("send_ql_notify", "QQ_NOTIFICATION_FORBIDDEN"),
                             ("do_sign", "QQ_SIGN_FORBIDDEN"), ("write_json", "QQ_CONFIG_WRITE_FORBIDDEN")):
            def blocked_save(account, tasks, action=action):
                if action == "write_json":
                    self.namespace["Config"].write_json(self.path, {})
                else:
                    self.namespace[action]("fixture")
            self.namespace["do_save"] = blocked_save
            with self.subTest(action=action), self.assertRaisesRegex(ROUTING.RoutingError, code):
                self.run_lane()
            self.assertEqual(self.path.read_bytes(), self.original_bytes)
            self.assertFalse(any(call[0].startswith("forbidden") for call in self.calls))


def leaf(fid, name, folder=False):
    return {"fid": fid, "file_name": name, "dir": folder, "size": 0 if folder else 123,
            "share_fid_token": "private-" + fid}


def binding(items, selected):
    ordered = sorted(items, key=lambda item: item["fid"])
    inventory = "".join("{}\0{}\0{}\0{}\n".format(item["fid"], "D" if item["dir"] else "F",
                       item["size"], item["file_name"]) for item in ordered)
    return hashlib.sha256(inventory.encode()).hexdigest() + ":" + "".join(
        "1" if item["fid"] in selected else "0" for item in ordered)


class DriveFixture:
    def __init__(self):
        self.source = {"scope": [leaf("sub", "4K 内封字幕", True), leaf("other", "other", True),
                                 leaf("image", "poster.jpg")],
                       "sub": [leaf("video", " 惊奇女士-S01E02.mp4"), leaf("skip", "敏感.mp4"),
                               leaf("caption", "02.srt")]}
        self.plan = {"scope": binding(self.source["scope"], {"sub", "image"}),
                     "sub": binding(self.source["sub"], {"video", "caption"})}
        self.task = {**task(), "shareurl": "https://pan.quark.cn/s/fixture?pwd=demo#/list/share/scope",
                     "qq_file_plan": self.plan}
        self.root = self.task["savepath"]
        self.paths = {}
        self.existing = {}
        self.saved = []
        self.reads = []
        self.batches = {}

    def get_stoken(self, share, code):
        print("private upstream output")
        assert (share, code) == ("fixture", "demo")
        return {"status": 200, "data": {"stoken": "token"}}

    def get_detail(self, share, stoken, folder):
        self.reads.append(folder)
        return {"code": 0, "data": {"list": self.source[folder].copy()}}

    def get_fids(self, paths):
        return [{"fid": self.paths[path], "file_path": path} for path in paths if path in self.paths]

    def mkdir(self, path):
        assert path not in self.paths
        fid = "folder" + str(len(self.paths))
        if path != self.root:
            parent, name = path.rsplit("/", 1)
            self.existing[self.paths[parent]].append(leaf(fid, name, True))
        self.paths[path] = fid
        self.existing[fid] = []
        return {"code": 0, "data": {"fid": fid}}

    def ls_dir(self, fid):
        return {"code": 0, "data": {"list": self.existing[fid]}}

    def save_file(self, ids, tokens, target, share, stoken):
        assert (share, stoken) == ("fixture", "token")
        assert 1 <= len(ids) <= 100 and tokens == ["private-" + fid for fid in ids]
        self.saved.append(ids)
        batch = str(len(self.saved))
        self.batches[batch] = []
        for fid in ids:
            item = next(file for items in self.source.values() for file in items if file["fid"] == fid)
            assert not item["dir"]
            self.existing[target].append(leaf("new-" + fid, item["file_name"]))
            self.batches[batch].append("new-" + fid)
        return {"code": 0, "data": {"task_id": batch}}

    def query_task(self, batch):
        return {"code": 0, "data": {"status": 2, "save_as": {"save_as_top_fids": self.batches[batch]}}}


class FilePlanTests(unittest.TestCase):
    def setUp(self):
        self.drive = DriveFixture()
        self.task = self.drive.task

    def execute(self):
        ROUTING.validate_tasklist([self.task], OWNER_B)
        with contextlib.redirect_stdout(io.StringIO()):
            ROUTING._execute_file_plan(self.drive, self.task)

    def test_only_selected_leaves_are_copied_under_the_exact_original_scope(self):
        self.execute()
        self.assertEqual(self.drive.reads, ["scope", "sub"])
        self.assertEqual(self.drive.saved, [["image"], ["caption", "video"]])
        self.assertEqual(set(self.drive.paths), {self.drive.root, self.drive.root + "/4K 内封字幕"})
        self.execute()
        self.assertEqual(len(self.drive.saved), 2, "complete retry must be read-only")

    def test_changed_nested_entry_missing_token_and_unreachable_folders_fail_before_first_write(self):
        for alter in (lambda d: d.source["sub"][1].update(file_name="changed.mp4"),
                      lambda d: d.source["sub"][0].update(size=999),
                      lambda d: d.source["sub"][0].pop("share_fid_token"),
                      lambda d: d.plan.update(other=d.plan["sub"]), lambda d: d.plan.pop("sub")):
            self.setUp()
            alter(self.drive)
            with self.assertRaises(ROUTING.RoutingError):
                self.execute()
            self.assertFalse(self.drive.paths)
            self.assertFalse(self.drive.saved)

    def test_scope_mismatch_malformed_digest_missing_owner_and_excessive_selection_are_refused(self):
        good = self.drive.plan["scope"]
        for plan in (None, {}, {"0": good}, {"scope": good[:-1] + "2"}, {"scope": "a" * 64 + ":0"},
                     {"scope": "a" * 64 + ":" + "1" * 513}, {"scope": good, "../bad": good},
                     {"scope": good, **{str(i): good for i in range(64)}},
                     {"scope": good, **{str(i): "a" * 64 + ":" + "1" * 512 for i in range(4)}}):
            with self.subTest(plan=plan), self.assertRaisesRegex(ROUTING.RoutingError, ROUTING.PLAN_INVALID):
                ROUTING.validate_tasklist([{**self.task, "qq_file_plan": plan}], OWNER_B)
        with self.assertRaises(ROUTING.RoutingError):
            ROUTING.parse_qq_request({"tasklist": [{"qq_file_plan": self.drive.plan}]}, {})

    def test_valid_digest_cannot_authorize_invalid_path_segments_or_duplicate_fids(self):
        for name in ("..", " .. ", "．．", "../out", "name\\outside", "%2f", "\x00", "a/b"):
            self.drive.source["scope"][0]["file_name"] = name
            self.drive.plan["scope"] = binding(self.drive.source["scope"], {"sub"})
            with self.subTest(name=name), self.assertRaises(ROUTING.RoutingError):
                self.execute()
        self.drive.source["scope"][0]["file_name"] = "nested"
        self.drive.source["scope"][1]["fid"] = "sub"
        self.drive.plan["scope"] = binding(self.drive.source["scope"], {"sub"})
        with self.assertRaises(ROUTING.RoutingError):
            self.execute()
        self.assertFalse(self.drive.paths)

    def test_retry_after_ambiguous_batch_checks_existing_files_and_only_submits_the_remaining_batch(self):
        items = [leaf(f"v{i:03}", f"{i}.mp4") for i in range(123)]
        self.drive.source = {"0": items}
        self.task["shareurl"] = self.task["shareurl"].partition("#")[0]
        self.task["qq_file_plan"] = {"0": binding(items, {i["fid"] for i in items})}
        with patch.object(self.drive, "query_task", side_effect=RuntimeError("private provider response")):
            with self.assertRaisesRegex(ROUTING.RoutingError, "^QUARK_FILE_PLAN_SAVE_FAILED$"):
                self.execute()
        self.execute()
        self.assertEqual([len(batch) for batch in self.drive.saved], [100, 23])
        self.assertEqual(self.drive.saved[0] + self.drive.saved[1], [i["fid"] for i in items])

    def test_existing_unrelated_files_and_size_changes_stop_retries(self):
        self.execute()
        nested = self.drive.existing[self.drive.paths[self.drive.root + "/4K 内封字幕"]]
        nested.append(leaf("rogue", "old.mp4"))
        with self.assertRaisesRegex(ROUTING.RoutingError, ROUTING.PLAN_DESTINATION):
            self.execute()
        nested.pop()
        nested[0]["size"] += 1
        with self.assertRaisesRegex(ROUTING.RoutingError, ROUTING.PLAN_DESTINATION):
            self.execute()
        self.assertEqual(len(self.drive.saved), 2)

    def test_unexpected_content_added_during_transfer_never_gets_a_completion_marker(self):
        query = self.drive.query_task
        def mutate(batch):
            result = query(batch)
            if batch == "2":
                self.drive.existing[self.drive.paths[self.drive.root]].append(leaf("rogue", "extra.mp4"))
            return result
        with patch.object(self.drive, "query_task", side_effect=mutate):
            with self.assertRaisesRegex(ROUTING.RoutingError, ROUTING.PLAN_DESTINATION):
                self.execute()
        self.assertEqual(len(self.drive.saved), 2)

    def test_wrong_hosts_malformed_fragments_and_duplicate_codes_do_not_widen_to_share_root(self):
        for url in ("https://pan.quark.cn/s/fixture#/other/scope", "https://pan.quark.cn/s/fixture#/list/share/../scope",
                    "https://pan.quark.cn/s/fixture?pwd=x&pwd=y#/list/share/scope",
                    "https://pan.quark.cn.example.com/s/fixture#/list/share/scope"):
            self.task["shareurl"] = url
            with self.subTest(url=url), self.assertRaisesRegex(ROUTING.RoutingError, ROUTING.PLAN_INVALID):
                self.execute()
        self.assertFalse(self.drive.reads)
        self.assertFalse(self.drive.paths)

    def test_provider_error_uses_only_fixed_diagnoses(self):
        with patch.object(self.drive, "get_stoken", return_value={"code": 1, "message": "分享已失效 secret"}):
            with self.assertRaisesRegex(ROUTING.RoutingError, "^QUARK_FILE_PLAN_SOURCE 分享已失效$"):
                self.execute()
        self.assertFalse(self.drive.paths)


class SourcePatchTests(unittest.TestCase):
    def patch_fixture(self, source, script=False):
        name = "FROZEN_SCRIPT_SHA256" if script else "FROZEN_RUN_SHA256"
        function = ROUTING.patch_script_source if script else ROUTING.patch_run_source
        with patch.object(ROUTING, name, hashlib.sha256(source.encode()).hexdigest()):
            return function(source)

    def test_patches_are_idempotent_and_preserve_the_entire_original_elsewhere(self):
        for source, name, function in ((run_fixture(), "FROZEN_RUN_SHA256", ROUTING.patch_run_source),
                                       (script_fixture(), "FROZEN_SCRIPT_SHA256", ROUTING.patch_script_source)):
            with patch.object(ROUTING, name, hashlib.sha256(source.encode()).hexdigest()):
                changed = function(source)
                compile(changed, "fixture", "exec")
                self.assertEqual(function(changed), changed)
                self.assertNotEqual(source, changed)
                with self.assertRaises(ROUTING.RoutingError):
                    function(changed + "\n# unreviewed change\n")

    def test_exact_previous_qq_patch_upgrades_to_the_same_verified_frozen_source(self):
        source = script_fixture()
        previous = source
        for old, new in ROUTING.PREVIOUS_SCRIPT_REPLACEMENTS:
            self.assertEqual(previous.count(old), 1)
            previous = previous.replace(old, new, 1)
        with patch.object(ROUTING, "FROZEN_SCRIPT_SHA256", hashlib.sha256(source.encode()).hexdigest()), \
                patch.object(ROUTING, "PREVIOUS_SCRIPT_SHA256", hashlib.sha256(previous.encode()).hexdigest()):
            upgraded = ROUTING.patch_script_source(previous)
            self.assertEqual(upgraded, ROUTING.patch_script_source(source))
            self.assertEqual(upgraded, ROUTING.patch_script_source(upgraded))
            with self.assertRaises(ROUTING.RoutingError):
                ROUTING.patch_script_source(previous + "\n# unreviewed change\n")

    def test_prewrite_rejection_returns_before_legacy_banners_and_preserves_normal_entrypoint(self):
        import ast
        source = script_fixture().replace("    global CONFIG_DATA\n",
                "    global CONFIG_DATA\n    print('synthetic legacy banner')\n", 1)
        changed = self.patch_fixture(source, script=True)
        node = next(node for node in ast.parse(changed).body if isinstance(node, ast.FunctionDef) and node.name == "main")
        calls = []
        def rejected(*args):
            calls.append(("qq", args[:3]))
            print("GYING_QQ_TRANSFER_NOT_STARTED account_bound=true")
            raise ROUTING.RoutingError("QUARK_ACCOUNT_NOT_READY")
        ns = {"os": types.SimpleNamespace(environ={ROUTING.ACCOUNT_ENV: OWNER_B, "TASKLIST": "[fixture]", "QUARK_TEST": "true"}),
              "sys": types.SimpleNamespace(argv=["script", "config.json"]), "CONFIG_DATA": {},
              "ACCOUNT_ENV": ROUTING.ACCOUNT_ENV, "RoutingError": ROUTING.RoutingError,
              "execute_qq_lane": rejected, "legacy_test": lambda: calls.append(("legacy_test",)),
              "legacy_schedule": lambda: calls.append(("legacy_schedule",)),
              "send_ql_notify": lambda *args: calls.append(("notify",)),
              "Config": types.SimpleNamespace(write_json=lambda *args: calls.append(("config_write",)))}
        exec(compile(ast.Module(body=[node], type_ignores=[]), "patched-main-with-banners", "exec"), ns)
        output = io.StringIO()
        with contextlib.redirect_stdout(output), self.assertRaises(SystemExit) as stopped:
            ns["main"]()
        self.assertEqual(stopped.exception.code, 2)
        self.assertEqual(output.getvalue(), "GYING_QQ_TRANSFER_NOT_STARTED account_bound=true\n"
                "GYING_QQ_TRANSFER_ERROR code=QUARK_ACCOUNT_NOT_READY\n")
        self.assertEqual(calls, [("qq", ("config.json", OWNER_B, "[fixture]"))])
        calls.clear()
        ns["os"].environ = {}
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            ns["main"]()
        self.assertEqual(output.getvalue(), "synthetic legacy banner\n")
        self.assertEqual(calls, [("legacy_schedule",), ("notify",), ("config_write",)])

    def test_changed_original_or_ambiguous_anchor_is_rejected(self):
        source = run_fixture()
        with self.assertRaises(ROUTING.RoutingError):
            ROUTING.patch_run_source(source)
        source += 'def another():\n        process_env = os.environ.copy()\n'
        with patch.object(ROUTING, "FROZEN_RUN_SHA256", hashlib.sha256(source.encode()).hexdigest()):
            with self.assertRaisesRegex(ROUTING.RoutingError, "UPSTREAM_PATCH_ANCHOR_AMBIGUOUS"):
                ROUTING.patch_run_source(source)

    def test_both_files_validate_before_any_file_is_written(self):
        with tempfile.TemporaryDirectory() as directory:
            first, second = Path(directory) / "run.py", Path(directory) / "script.py"
            first.write_text(run_fixture(), encoding="utf-8")
            second.write_text("# incompatible upstream", encoding="utf-8")
            before = first.read_bytes()
            with patch.object(ROUTING, "FROZEN_RUN_SHA256", hashlib.sha256(before).hexdigest()):
                with self.assertRaises(ROUTING.RoutingError):
                    ROUTING.patch_files(first, second)
            self.assertEqual(first.read_bytes(), before)

    def test_patched_main_returns_before_tests_schedules_and_configuration_write(self):
        import ast
        changed = self.patch_fixture(script_fixture(), script=True)
        node = next(node for node in ast.parse(changed).body if isinstance(node, ast.FunctionDef) and node.name == "main")
        calls = []
        ns = {"os": types.SimpleNamespace(environ={ROUTING.ACCOUNT_ENV: OWNER_B, "TASKLIST": "[fixture]", "QUARK_TEST": "true"}),
              "sys": types.SimpleNamespace(argv=["script", "config.json"]), "CONFIG_DATA": {},
              "ACCOUNT_ENV": ROUTING.ACCOUNT_ENV, "RoutingError": ROUTING.RoutingError,
              "execute_qq_lane": lambda *args: calls.append(("qq", args[:3])),
              "legacy_test": lambda: calls.append(("legacy_test",)),
              "legacy_schedule": lambda: calls.append(("legacy_schedule",)),
              "send_ql_notify": lambda *args: calls.append(("notify",)),
              "Config": types.SimpleNamespace(write_json=lambda *args: calls.append(("config_write",)))}
        exec(compile(ast.Module(body=[node], type_ignores=[]), "patched-main", "exec"), ns)
        ns["main"]()
        self.assertEqual(calls, [("qq", ("config.json", OWNER_B, "[fixture]"))])
        calls.clear()
        ns["os"].environ = {}
        ns["main"]()
        self.assertEqual(calls, [("legacy_schedule",), ("notify",), ("config_write",)])

    def http_route(self, body, environment=None):
        import ast
        changed = self.patch_fixture(run_fixture())
        node = next(node for node in ast.parse(changed).body if isinstance(node, ast.FunctionDef) and node.name == "run_script_now")
        calls = []
        namespace = {
            "app": types.SimpleNamespace(route=lambda *args, **kwargs: lambda function: function),
            "is_login": lambda: True, "jsonify": lambda value: value,
            "request": types.SimpleNamespace(json=body, get_json=lambda **kwargs: body),
            "parse_qq_request": ROUTING.parse_qq_request, "RoutingError": ROUTING.RoutingError,
            "child_environment": ROUTING.child_environment,
            "config_data": {"cookie": [COOKIE_A, COOKIE_B]},
            "os": types.SimpleNamespace(environ={} if environment is None else environment),
            "json": json, "PYTHON_PATH": "python", "SCRIPT_PATH": "script.py", "CONFIG_PATH": "config.json",
            "subprocess": types.SimpleNamespace(Popen=lambda command, **kwargs: calls.append((command, kwargs))),
            "stream_with_context": lambda value: value, "Response": lambda value, **kwargs: list(value),
        }
        exec(compile(ast.Module(body=[node], type_ignores=[]), "http-route", "exec"), namespace)
        return namespace["run_script_now"](), calls

    def test_http_request_binds_owner_to_child_without_dangerous_environment_flags(self):
        response, calls = self.http_route(request(), {"QUARK_TEST": "true", "COOKIE": "unused", "EXAMPLE": "keep"})
        self.assertEqual(response, ["started"])
        self.assertEqual(len(calls), 1)
        command, kwargs = calls[0]
        self.assertEqual(command, ["python", "-u", "script.py", "config.json"])
        environment = kwargs["env"]
        self.assertEqual(environment[ROUTING.ACCOUNT_ENV], OWNER_B)
        self.assertNotIn("QUARK_TEST", environment)
        self.assertNotIn("COOKIE", environment)
        self.assertEqual(environment["EXAMPLE"], "keep")
        self.assertEqual(json.loads(environment["TASKLIST"]), [task()])

    def test_invalid_http_route_never_launches_child(self):
        for body in (request("f" * 64), {**request(), "quark_test": True},
                     {**request(), "tasklist": []}, {**request(), "tasklist": [task(), task()]}):
            with self.subTest(body=body):
                (response, status), calls = self.http_route(body)
                self.assertEqual(status, 400)
                self.assertFalse(response["success"])
                self.assertEqual(calls, [])

    def test_original_http_route_preserves_task_and_environment(self):
        value = {"tasklist": [{"taskname": "legacy", "savepath": "/archive"}]}
        response, calls = self.http_route(value, {"EXAMPLE": "keep"})
        self.assertEqual(response, ["started"])
        environment = calls[0][1]["env"]
        self.assertNotIn(ROUTING.ACCOUNT_ENV, environment)
        self.assertEqual(json.loads(environment["TASKLIST"]), value["tasklist"])
        self.assertEqual(environment["EXAMPLE"], "keep")

    def test_capability_endpoint_requires_login_and_never_starts_process(self):
        import ast
        changed = self.patch_fixture(run_fixture())
        node = next(node for node in ast.parse(changed).body if isinstance(node, ast.FunctionDef) and node.name == "get_execution_capabilities")
        decorator = types.SimpleNamespace(route=lambda *args, **kwargs: lambda function: function)
        ns = {"app": decorator, "jsonify": lambda value: value, "is_login": lambda: False,
              "execution_capabilities": ROUTING.execution_capabilities}
        exec(compile(ast.Module(body=[node], type_ignores=[]), "capability", "exec"), ns)
        response, status = ns["get_execution_capabilities"]()
        self.assertEqual(status, 401)
        self.assertFalse(response["success"])
        ns["is_login"] = lambda: True
        self.assertEqual(ns["get_execution_capabilities"](),
                         {"success": True, "data": {"qq_account_routing": True, "qq_account_routing_version": 1,
                                                     "qq_file_plan": True}})


if __name__ == "__main__":
    unittest.main()
