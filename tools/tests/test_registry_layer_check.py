import gzip
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import urllib.request
import zlib

from tools.maintenance import registry_layer_check as CHECK


def digest(content):
    return "sha256:" + hashlib.sha256(content).hexdigest()


def layer(content):
    compressed = gzip.compress(content, mtime=0)
    return compressed, {"digest": digest(compressed), "size": len(compressed),
                        "mediaType": "application/vnd.oci.image.layer.v1.tar+gzip"}, digest(content)


def reviewed(layers=None, diff_ids=None):
    compressed, entry, diff_id = layer(b"fixture")
    layers, diff_ids = layers or [entry], diff_ids or [diff_id]
    return {"repository": CHECK.REPOSITORY, "imageId": "sha256:" + "a" * 64, "architecture": "amd64", "os": "linux",
            "index": {"digest": "sha256:" + "a" * 64, "bytes": 100},
            "platformManifest": {"digest": "sha256:" + "b" * 64, "bytes": 100},
            "configuration": {"digest": "sha256:" + "c" * 64, "bytes": 100},
            "layerHeadReceipts": [{"digest": value["digest"], "expectedCompressedBytes": value["size"]} for value in layers],
            "localDiffIds": diff_ids, "totalCompressedLayerBytes": sum(value["size"] for value in layers)}


class Response(io.BytesIO):
    def __init__(self, content):
        super().__init__(content)
        self.headers = {"Content-Length": str(len(content))}


class RegistryLayerCheckTest(unittest.TestCase):
    def verify(self, compressed, entry, diff_id):
        verifier = CHECK.LayerVerifier(entry, diff_id, CHECK.Budget())
        for offset in range(0, len(compressed), 7):
            verifier.feed(compressed[offset:offset + 7])
        return verifier.finish()

    def test_streaming_digest_and_diffid_include_all_bytes_without_extraction(self):
        content = b"a large compressible tar-like stream" * 12000
        compressed, entry, diff_id = layer(content)
        result = self.verify(compressed, entry, diff_id)
        self.assertTrue(result["verified"])
        self.assertEqual(len(content), result["uncompressedBytesRead"])
        self.assertEqual(len(compressed), result["compressedBytesRead"])

    def test_truncated_gzip_is_not_a_complete_layer_even_with_its_compressed_digest(self):
        compressed, entry, diff_id = layer(b"fixture")
        entry.update(size=len(compressed) - 1, digest=digest(compressed[:-1]))
        with self.assertRaises(ValueError):
            self.verify(compressed[:-1], entry, diff_id)

    def test_corrupt_crc_is_rejected(self):
        compressed, entry, diff_id = layer(b"fixture")
        altered = compressed[:-8] + bytes([compressed[-8] ^ 1]) + compressed[-7:]
        entry["digest"] = digest(altered)
        with self.assertRaises(zlib.error):
            self.verify(altered, entry, diff_id)

    def test_wrong_digest_or_diffid_is_rejected(self):
        compressed, entry, diff_id = layer(b"fixture")
        for altered, expected in (({**entry, "digest": "sha256:" + "d" * 64}, diff_id),
                                  (entry, "sha256:" + "d" * 64)):
            with self.subTest(expected=expected), self.assertRaises(ValueError):
                self.verify(compressed, altered, expected)

    def test_concatenated_members_and_trailing_bytes_fail_closed(self):
        compressed, entry, diff_id = layer(b"fixture")
        for extra in (b"\x00", gzip.compress(b"other", mtime=0)):
            combined = compressed + extra
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                self.verify(combined, {**entry, "size": len(combined), "digest": digest(combined)}, diff_id)

    def test_decompression_and_compressed_input_are_bounded(self):
        compressed, entry, diff_id = layer(b"a" * CHECK.CHUNK * 3)
        with mock.patch.object(CHECK, "UNCOMPRESSED_BYTES", CHECK.CHUNK), self.assertRaises(ValueError):
            self.verify(compressed, entry, diff_id)
        verifier = CHECK.LayerVerifier(entry, diff_id, CHECK.Budget())
        with self.assertRaises(ValueError):
            verifier.feed(b"a" * (CHECK.CHUNK + 1))
        with self.assertRaises(ValueError):
            verifier.feed(compressed + b"\x00")

    def test_wall_cpu_and_total_transfer_budgets_stop_execution(self):
        for attribute in ("wall_start", "cpu_start"):
            budget = CHECK.Budget()
            setattr(budget, attribute, -10 ** 9)
            with self.subTest(attribute=attribute), self.assertRaises(TimeoutError):
                budget.check()
        with mock.patch.object(CHECK, "COMPRESSED_BYTES", 1), self.assertRaises(ValueError):
            CHECK.Budget().add("compressed", 2)

    def test_final_receipt_uses_same_output_budget_after_execution_timeout(self):
        budget = CHECK.Budget()
        budget.wall_start = -10 ** 9
        with tempfile.TemporaryDirectory() as directory:
            CHECK.save(Path(directory), "failure.json", {"verificationComplete": False}, budget)
            self.assertGreater(budget.output, 0)
            with mock.patch.object(CHECK, "OUTPUT_BYTES", budget.output), self.assertRaises(ValueError):
                CHECK.save(Path(directory), "second.json", {}, budget)

    def test_manifest_configuration_matches_the_ordered_diffids_not_a_set(self):
        compressed, entry, diff_id = layer(b"fixture")
        expected = reviewed([entry, entry], [diff_id, diff_id])
        selected = {"digest": expected["platformManifest"]["digest"], "size": expected["platformManifest"]["bytes"],
                    "platform": {"architecture": "amd64", "os": "linux"}}
        config_entry = {"digest": expected["configuration"]["digest"], "size": expected["configuration"]["bytes"]}
        index, manifest = {"manifests": [selected]}, {"config": config_entry, "layers": [entry, entry]}
        config = {"architecture": "amd64", "os": "linux", "rootfs": {"type": "layers", "diff_ids": [diff_id, diff_id]}}
        registry = mock.Mock()
        registry.metadata.side_effect = [index, manifest, config]
        self.assertEqual([entry, entry], CHECK.manifests(registry, expected))
        config["rootfs"]["diff_ids"] = [diff_id]
        registry.metadata.side_effect = [index, manifest, config]
        with self.assertRaises(ValueError):
            CHECK.manifests(registry, expected)

    def test_complete_fixture_marks_layer_bytes_only_and_no_restore(self):
        compressed, entry, diff_id = layer(b"fixture")
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory) / "expected.json", Path(directory) / "evidence"
            source.write_text(json.dumps(reviewed()))
            output.mkdir()
            registry = mock.Mock()
            registry.open.return_value = Response(compressed)
            with mock.patch.object(CHECK, "Registry", return_value=registry), \
                    mock.patch.object(CHECK, "manifests", return_value=[entry]), \
                    mock.patch("sys.stdout", new_callable=io.StringIO):
                self.assertEqual(0, CHECK.main(["--expectation", str(source), "--execute", "--output", str(output)]))
            result = json.loads((output / "result.json").read_text())
            self.assertTrue(result["verificationComplete"])
            self.assertEqual(len(compressed), result["downloadedCompressedBytes"])
            for key in ("engineRestoreProven", "runnableRestoreProven", "deletionAuthorized", "rootFilesystemWritten"):
                self.assertFalse(result[key])
            self.assertEqual({"plan.json", "result.json", "layer-000.json"}, {path.name for path in output.iterdir()})

    def test_failure_type_is_exported_but_token_url_and_exception_text_are_not(self):
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory) / "expected.json", Path(directory) / "evidence"
            source.write_text(json.dumps(reviewed()))
            output.mkdir()
            registry = mock.Mock()
            registry.authenticate.side_effect = RuntimeError("https://signed.example/blob?token=private")
            with mock.patch.object(CHECK, "Registry", return_value=registry), \
                    mock.patch("sys.stdout", new_callable=io.StringIO) as stream:
                self.assertEqual(1, CHECK.main(["--expectation", str(source), "--execute", "--output", str(output)]))
            saved = (output / "result.json").read_text()
            self.assertIn("RuntimeError", saved)
            self.assertNotIn("private", saved + stream.getvalue())
            self.assertNotIn("signed.example", saved + stream.getvalue())

    def test_reviewed_scope_rejects_authority_platform_digest_size_and_duplicate_json(self):
        original = reviewed()
        self.assertEqual(original, CHECK.expectation(json.dumps(original).encode()))
        for key, value in (("repository", "https://other.example/openclaw/openclaw"), ("architecture", "arm64"),
                           ("imageId", "latest"), ("totalCompressedLayerBytes", True), ("localDiffIds", [])):
            with self.subTest(key=key), self.assertRaises(ValueError):
                CHECK.expectation(json.dumps({**original, key: value}).encode())
        with self.assertRaises(ValueError):
            CHECK.decode(b'{"imageId":1,"imageId":2}')
        with self.assertRaises(ValueError):
            CHECK.descriptor({"digest": "sha256:" + "a" * 64, "size": True})

    def test_redirect_rejects_unreviewed_hosts_and_strips_cross_authority_bearer(self):
        request = urllib.request.Request(CHECK.PREFIX + "/blobs/" + "a" * 64,
                                         headers={"Authorization": "Bearer private", "User-Agent": "fixture"})
        handler = CHECK.ScopedRedirect()
        redirected = handler.redirect_request(request, None, 307, "", {},
                                              "https://pkg-containers.githubusercontent.com/blob?signed=private")
        self.assertIsNone(redirected.get_header("Authorization"))
        same = handler.redirect_request(request, None, 307, "", {}, CHECK.PREFIX + "/other")
        self.assertEqual("Bearer private", same.get_header("Authorization"))
        for url in ("http://ghcr.io/blob", "https://attacker.example/blob", "https://private@ghcr.io/blob",
                    "https://ghcr.io:8443/blob", "https://ghcr.io/blob#fragment"):
            with self.subTest(url=url), self.assertRaises(ValueError):
                handler.redirect_request(request, None, 307, "", {}, url)

    def test_repeated_blob_preserves_config_sequence_without_repeated_download(self):
        compressed, entry, diff_id = layer(b"fixture")
        layers = [entry, entry]
        expected = reviewed(layers, [diff_id, diff_id])
        result, budget = {"layers": []}, CHECK.Budget()
        registry = mock.Mock()
        registry.open.return_value = Response(compressed)
        with tempfile.TemporaryDirectory() as directory:
            CHECK.verify_layers(registry, layers, expected, Path(directory), result, budget)
            self.assertEqual(2, len(list(Path(directory).iterdir())))
        self.assertTrue(result["verificationComplete"])
        self.assertEqual(1, registry.open.call_count)
        self.assertEqual(0, result["layers"][1]["reusedFromIndex"])
        self.assertEqual(len(compressed), budget.compressed)

    def test_repeated_blob_cannot_map_to_a_different_diffid(self):
        compressed, entry, diff_id = layer(b"fixture")
        expected = reviewed([entry, entry], [diff_id, "sha256:" + "d" * 64])
        registry = mock.Mock()
        registry.open.return_value = Response(compressed)
        result = {"layers": []}
        with tempfile.TemporaryDirectory() as directory, self.assertRaises(ValueError):
            CHECK.verify_layers(registry, [entry, entry], expected, Path(directory), result, CHECK.Budget())
        self.assertFalse(result["layers"][-1]["verified"])

    def test_layer_failure_retains_partial_bytes_and_never_exports_exception_text(self):
        compressed, entry, diff_id = layer(b"fixture")
        registry = mock.Mock()
        registry.open.return_value = Response(compressed[:-1])
        result = {"layers": []}
        with tempfile.TemporaryDirectory() as directory, self.assertRaises(ValueError):
            CHECK.verify_layers(registry, [entry], reviewed(), Path(directory), result, CHECK.Budget())
        self.assertEqual("ValueError", result["layers"][0]["errorType"])
        self.assertFalse(result["layers"][0]["verified"])

    def test_plan_is_offline_and_does_not_create_evidence_or_claim_restore(self):
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory) / "expected.json", Path(directory) / "absent"
            source.write_text(json.dumps(reviewed()))
            with mock.patch.object(CHECK, "Registry", side_effect=AssertionError("No network in plan")), \
                    mock.patch("sys.stdout", new_callable=io.StringIO) as stream:
                self.assertEqual(0, CHECK.main(["--expectation", str(source), "--output", str(output)]))
                result = json.loads(stream.getvalue())
            self.assertFalse(output.exists())
            self.assertTrue(result["planOnly"])
            for key in ("verificationComplete", "engineRestoreProven", "runnableRestoreProven", "deletionAuthorized"):
                self.assertFalse(result[key])

    def test_existing_evidence_is_never_replaced(self):
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory) / "expected.json", Path(directory) / "evidence"
            source.write_text(json.dumps(reviewed()))
            output.mkdir()
            (output / "result.json").write_text("retain")
            with mock.patch.object(CHECK, "Registry", side_effect=AssertionError("No network before ownership check")), \
                    mock.patch("sys.stdout", new_callable=io.StringIO):
                self.assertEqual(1, CHECK.main(["--expectation", str(source), "--execute", "--output", str(output)]))
            self.assertEqual("retain", (output / "result.json").read_text())


if __name__ == "__main__":
    unittest.main()
