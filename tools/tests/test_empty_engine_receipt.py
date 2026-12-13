import unittest

from tools.maintenance import empty_engine_receipt as CHECK


def inputs():
    before = {name: name + ":[1]" for name in CHECK.NAMESPACES}
    inside = {name: name + ":[2]" for name in CHECK.NAMESPACES}
    inside.update(processId=1, memoryMax=384 * 1024 ** 2, swapMax=0, cpuMax="50000 100000",
                  fsBlockSize=4096, fsBlockCount=1525656)
    run = "a" * 32
    info = dict(id="private-id", name="gying-m1-" + run[:8], root="/tmp/store/docker", driver="overlayfs",
                cgroupDriver="cgroupfs", cgroupVersion="2", images=0, containers=0, serverVersion="29.7.2")
    counters = dict(memoryPeakBytes=92205056, oom=0, oom_kill=0)
    cleanup = {name: True for name in ("cgroupRemoved", "loopDetached", "nativeTemporaryDirectoryRemoved",
                                      "temporaryDiskRemoved", "productionUnchanged")}
    return [before, inside, info, counters, cleanup, "production-id", run, "29.7.2"]


class EmptyEngineReceiptTest(unittest.TestCase):
    def test_complete_receipt_has_narrow_explicit_scope(self):
        result = CHECK.validate(*inputs())
        self.assertTrue(result["completeEmptyEngineReceiptPassed"])
        self.assertFalse(result["imageRestoreProven"])
        self.assertFalse(result["deletionAuthorized"])

    def test_original_duplicate_pid_is_rejected_not_reinterpreted(self):
        with self.assertRaises(ValueError):
            CHECK.decode(b'{"pid":1,"pid":"pid:[2]"}')

    def test_unrecorded_before_namespace_cannot_pass(self):
        values = inputs()
        values[0].pop("pid")
        with self.assertRaises(ValueError):
            CHECK.validate(*values)

    def test_every_namespace_must_be_private_and_match_its_type(self):
        for name in CHECK.NAMESPACES:
            for value in (name + ":[1]", "pid:[2]" if name != "pid" else "mnt:[2]", None):
                values = inputs()
                values[1][name] = value
                with self.subTest(name=name, value=value), self.assertRaises(ValueError):
                    CHECK.validate(*values)

    def test_process_limits_and_filesystem_cannot_be_coerced_or_relaxed(self):
        for name, value in (("processId", True), ("memoryMax", 512 * 1024 ** 2), ("swapMax", 1),
                            ("cpuMax", "max 100000"), ("fsBlockCount", 2_000_000), ("fsBlockSize", True),
                            ("fsBlockCount", -1), ("fsBlockSize", -4096)):
            values = inputs()
            values[1][name] = value
            with self.subTest(name=name), self.assertRaises(ValueError):
                CHECK.validate(*values)

    def test_production_engine_or_nonempty_store_is_rejected(self):
        for name, value in (("id", "production-id"), ("root", "/var/lib/docker"), ("images", 1),
                            ("containers", True), ("name", "docker-desktop"), ("serverVersion", "other")):
            values = inputs()
            values[2][name] = value
            with self.subTest(name=name), self.assertRaises(ValueError):
                CHECK.validate(*values)

    def test_missing_peak_and_oom_proof_are_rejected(self):
        for name, value in (("memoryPeakBytes", None), ("memoryPeakBytes", 512 * 1024 ** 2), ("oom", 1),
                            ("oom_kill", False)):
            values = inputs()
            values[3][name] = value
            with self.subTest(name=name, value=value), self.assertRaises(ValueError):
                CHECK.validate(*values)

    def test_every_cleanup_and_identity_gate_is_mandatory(self):
        for name in inputs()[4]:
            values = inputs()
            values[4][name] = False
            with self.subTest(name=name), self.assertRaises(ValueError):
                CHECK.validate(*values)

    def test_json_budget_and_all_duplicate_keys_fail_closed(self):
        with self.assertRaises(ValueError):
            CHECK.decode(b" " * 65537)
        with self.assertRaises(ValueError):
            CHECK.decode(b'{"inside":{"processId":1,"processId":2}}')
        self.assertEqual({"processId": 1, "pid": "pid:[2]"}, CHECK.decode(b'{"processId":1,"pid":"pid:[2]"}'))


if __name__ == "__main__":
    unittest.main()
