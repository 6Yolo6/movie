import importlib.util
import contextlib
import hashlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock


PATH = Path(__file__).resolve().parents[1] / 'maintenance' / 'bge_runtime_probe.py'
SPEC = importlib.util.spec_from_file_location('bge_runtime_probe', PATH)
PROBE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PROBE)


def response():
    return {'model': PROBE.MODEL, 'total_duration': 9_000_000, 'load_duration': 4_000_000, 'prompt_eval_count': 20,
            'embeddings': [[1.0] + [0.0] * 1023]}


class BgeRuntimeProbeTest(unittest.TestCase):
    def test_request_preserves_existing_cpu_unload_and_context_policy(self):
        self.assertEqual(PROBE.payload('synthetic'), {'model': 'bge-m3:latest', 'input': ['synthetic'],
            'truncate': False, 'keep_alive': 0, 'options': {'num_gpu': 0, 'num_ctx': 4096}})

    def test_non_load_time_is_reported_without_exporting_vectors(self):
        reviewed = PROBE.metrics(response())
        self.assertEqual(reviewed['serverTotalMillis'], 9)
        self.assertEqual(reviewed['serverLoadMillis'], 4)
        self.assertEqual(reviewed['serverNonLoadMillis'], 5)
        self.assertEqual(reviewed['dimensions'], 1024)
        self.assertEqual(reviewed['vectorNorm'], 1)
        self.assertNotIn('embeddings', reviewed)
        self.assertEqual(len(reviewed['vectorSha256']), 64)

    def test_missing_negative_or_inconsistent_metrics_are_rejected(self):
        for field, value in [('model', 'different-model'), ('total_duration', None), ('total_duration', True),
                             ('prompt_eval_count', -1), ('load_duration', 10_000_000)]:
            invalid = response()
            invalid[field] = value
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                PROBE.metrics(invalid)

    def test_invalid_vectors_are_rejected(self):
        for vector in [[0.0] * 1024, [1.0], [float('nan')] * 1024, [1e308] * 1024, [True] * 1024]:
            invalid = response()
            invalid['embeddings'] = [vector]
            with self.subTest(length=len(vector)), self.assertRaises(ValueError):
                PROBE.metrics(invalid)
        invalid = response()
        invalid['embeddings'] *= 2
        with self.assertRaises(ValueError):
            PROBE.metrics(invalid)

    def test_loaded_models_and_unobservable_model_state_prohibit_start(self):
        PROBE.require_unloaded({'models': []})
        for status in [{}, {'models': [{'name': PROBE.MODEL}]}]:
            with self.assertRaises(ValueError):
                PROBE.require_unloaded(status)

    def test_only_reviewed_existing_f16_model_is_accepted(self):
        model = {'name': PROBE.MODEL, 'digest': 'a' * 64, 'size': 1_157_672_605,
                 'details': {'family': 'bert', 'quantization_level': 'F16'}}
        self.assertEqual(PROBE.model_identity({'models': [model]})['precision'], 'F16')
        for models in [[], [model, model], [{**model, 'digest': 'invalid'}],
                       [{**model, 'details': {'family': 'bert', 'quantization_level': 'Q8_0'}}]]:
            with self.assertRaises(ValueError):
                PROBE.model_identity({'models': models})

    def test_remote_routes_and_invalid_ports_are_rejected_before_network(self):
        for port in [True, 80, 65536]:
            with self.assertRaises(ValueError):
                PROBE.Client(port)
        client = PROBE.Client(21434)
        for route in ['https://example.com/api/embed', '/api/generate', '/api/pull']:
            with self.assertRaises(ValueError):
                client.request(route)
        with self.assertRaises(ValueError):
            client.request('/api/ps', {'input': ['synthetic']})
        with self.assertRaises(ValueError):
            client.request('/api/embed')

    def test_client_timing_uses_the_high_resolution_monotonic_counter(self):
        client = mock.Mock()
        client.request.return_value = response()
        with mock.patch.object(PROBE.threading, 'Thread') as thread, mock.patch.object(
                PROBE.time, 'perf_counter_ns', side_effect=[1_000_000_000, 1_012_500_000]):
            thread.return_value.is_alive.return_value = False
            reviewed = PROBE.observe_request(client, 'synthetic')
        self.assertEqual(reviewed['clientWallMillis'], 12.5)
        self.assertEqual(reviewed['clientMinusServerMillis'], 3.5)
        client.request.assert_called_once_with('/api/embed', PROBE.payload('synthetic'), timeout=30)

    def test_run_freezes_source_policy_and_incomplete_admission_without_external_calls(self):
        model = {'name': PROBE.MODEL, 'digest': 'a' * 64, 'size': 1_157_672_605,
                 'details': {'family': 'bert', 'quantization_level': 'F16'}}
        client = mock.Mock()
        client.request.side_effect = lambda route: {
            '/api/version': {'version': '0.11.11'}, '/api/tags': {'models': [model]}, '/api/ps': {'models': []}
        }[route]
        reviewed = {**PROBE.metrics(response()), 'clientWallMillis': 12.5,
                    'clientMinusServerMillis': 3.5, 'samples': [], 'sampleFailures': 0}
        identity = {'processId': 1, 'startedAt': 'fixed', 'name': 'ollama.exe'}
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            output = root / 'evidence'
            arguments = ['probe', '--output', str(output), '--repeats', '1', '--run']
            with mock.patch.object(sys, 'argv', arguments), mock.patch.object(PROBE, 'Client', return_value=client), \
                    mock.patch.object(PROBE.subprocess, 'check_output', return_value=str(root / 'repo')), \
                    mock.patch.object(PROBE, 'server_identity', return_value=identity), \
                    mock.patch.object(PROBE, 'available_memory', return_value=4 * 1024 ** 3), \
                    mock.patch.object(PROBE, 'observe_request', return_value=reviewed), \
                    contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(PROBE.main(), 0)
            protocol = json.loads((output / 'protocol.json').read_text(encoding='utf-8'))
            result = json.loads((output / 'result.json').read_text(encoding='utf-8'))
            self.assertEqual((output / 'worker.py').read_bytes(), PATH.read_bytes())
            self.assertEqual(protocol['toolSha256'], hashlib.sha256(PATH.read_bytes()).hexdigest())
            self.assertNotIn('input', protocol['requestPolicy'])
            self.assertFalse(result['admitted'])
            self.assertTrue(result['completed'])
            self.assertLess(sum(path.stat().st_size for path in output.iterdir()), PROBE.EVIDENCE_LIMIT)
            self.assertTrue(all(call.args[0] in ('/api/version', '/api/tags', '/api/ps') for call in client.request.call_args_list))


if __name__ == '__main__':
    unittest.main()
