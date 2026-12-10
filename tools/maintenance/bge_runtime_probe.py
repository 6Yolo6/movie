import argparse
import ctypes
import datetime as dt
import hashlib
import json
import math
import os
from pathlib import Path
import re
import subprocess
import threading
import time
import urllib.request


MODEL = 'bge-m3:latest'
CASES = {
    'short-zh': '寻找关于太空探索和家庭关系的科幻电影。',
    'short-en': 'Science fiction films about space exploration and family relationships.',
    'long-zh': '寻找一部以太空探索为背景的科幻电影。故事需要同时关注科学探索与家庭关系，'
               '人物面对时间、距离和未知环境带来的困难，并通过合作作出重要决定。'
               '希望电影有清晰的人物动机和完整的叙事，而不只是展示视觉效果。'
               '请关注亲情、责任和探索之间的联系，同时保留对未知世界的好奇与思考。',
}
MINIMUM_FREE_BYTES = 3 * 1024 ** 3
EVIDENCE_LIMIT = 1024 ** 2


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        raise ValueError('A local model probe must not follow redirects')


def payload(text):
    return {'model': MODEL, 'input': [text], 'truncate': False, 'keep_alive': 0,
            'options': {'num_gpu': 0, 'num_ctx': 4096}}


def metrics(response):
    if response.get('model') != MODEL:
        raise ValueError('The response model differs from the requested BGE model')
    durations = {}
    for name in ['total_duration', 'load_duration', 'prompt_eval_count']:
        value = response.get(name)
        if type(value) is not int or value < 0:
            raise ValueError('Required nonnegative model timing or token count is missing')
        durations[name] = value
    if durations['load_duration'] > durations['total_duration']:
        raise ValueError('Model load time exceeds its total time')
    vectors = response.get('embeddings')
    if not isinstance(vectors, list) or len(vectors) != 1 or not isinstance(vectors[0], list):
        raise ValueError('Exactly one embedding is required')
    vector = vectors[0]
    if len(vector) != 1024 or any(type(value) not in (int, float) or not math.isfinite(value) for value in vector):
        raise ValueError('The expected finite 1024-dimensional vector is missing')
    norm = math.sqrt(math.fsum(value * value for value in vector))
    if not math.isfinite(norm) or not norm:
        raise ValueError('A zero or nonfinite embedding norm cannot be accepted')
    encoded = json.dumps(vector, separators=(',', ':'), allow_nan=False).encode('utf-8')
    return {'serverTotalMillis': durations['total_duration'] / 1e6,
            'serverLoadMillis': durations['load_duration'] / 1e6,
            'serverNonLoadMillis': (durations['total_duration'] - durations['load_duration']) / 1e6,
            'promptTokens': durations['prompt_eval_count'], 'dimensions': len(vector), 'vectorNorm': norm,
            'vectorSha256': hashlib.sha256(encoded).hexdigest()}


def model_identity(tags):
    matches = [model for model in tags.get('models', []) if model.get('name') == MODEL]
    if len(matches) != 1:
        raise ValueError('The existing BGE model must resolve exactly once')
    model = matches[0]
    details = model.get('details', {})
    if (not re.fullmatch('[0-9a-f]{64}', model.get('digest', ''))
            or details.get('family') != 'bert' or details.get('quantization_level') != 'F16'):
        raise ValueError('The reviewed BGE F16 model identity changed')
    return {'name': MODEL, 'digest': model['digest'], 'bytes': model['size'],
            'family': details['family'], 'precision': details['quantization_level']}


def require_unloaded(status):
    if not isinstance(status.get('models'), list) or status['models']:
        raise ValueError('The probe cannot start while a model is loaded')


def available_memory():
    if os.name != 'nt':
        raise ValueError('This probe requires the current Windows host memory guard')

    class MemoryStatus(ctypes.Structure):
        _fields_ = [('length', ctypes.c_ulong), ('load', ctypes.c_ulong),
                    ('totalPhysical', ctypes.c_ulonglong), ('availablePhysical', ctypes.c_ulonglong),
                    ('totalPageFile', ctypes.c_ulonglong), ('availablePageFile', ctypes.c_ulonglong),
                    ('totalVirtual', ctypes.c_ulonglong), ('availableVirtual', ctypes.c_ulonglong),
                    ('availableExtendedVirtual', ctypes.c_ulonglong)]

    status = MemoryStatus()
    status.length = ctypes.sizeof(status)
    if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(status)):
        raise RuntimeError('Host available memory is not observable')
    return status.availablePhysical


def server_identity(port):
    command = "$connections=@(Get-NetTCPConnection -State Listen -LocalAddress '127.0.0.1' -LocalPort " + str(port)
    command += " -ErrorAction Stop); if($connections.Count -ne 1){throw 'Expected one local model listener'};"
    command += "$process=Get-CimInstance Win32_Process -Filter ('ProcessId='+$connections[0].OwningProcess);"
    command += "[pscustomobject]@{processId=$process.ProcessId;startedAt=$process.CreationDate.ToUniversalTime().ToString('o');name=$process.Name}|ConvertTo-Json -Compress"
    result = subprocess.run(['powershell', '-NoProfile', '-NonInteractive', '-Command', command],
                            capture_output=True, timeout=15, creationflags=subprocess.CREATE_NO_WINDOW)
    if result.returncode or len(result.stdout) > 4096:
        raise ValueError('The model listener identity is not observable')
    identity = json.loads(result.stdout.decode('utf-8-sig'))
    if identity.get('name', '').lower() != 'ollama.exe' or not identity.get('processId') or not identity.get('startedAt'):
        raise ValueError('The expected model listener identity is missing')
    return identity


class Client:
    def __init__(self, port):
        if type(port) is not int or not 1024 <= port <= 65535:
            raise ValueError('A valid local model port is required')
        self.base = 'http://127.0.0.1:' + str(port)
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def request(self, route, body=None, timeout=3):
        if route not in ('/api/version', '/api/tags', '/api/ps', '/api/embed'):
            raise ValueError('Only fixed local model routes are allowed')
        if (route == '/api/embed') != (body is not None):
            raise ValueError('Only the embedding route may receive a request body')
        data = None if body is None else json.dumps(body, ensure_ascii=False).encode('utf-8')
        request = urllib.request.Request(self.base + route, data=data, headers={'Content-Type': 'application/json'})
        with self.opener.open(request, timeout=timeout) as response:
            raw = response.read(256 * 1024 + 1)
            if response.status != 200 or len(raw) > 256 * 1024:
                raise ValueError('Local model response exceeds the allowed scope')
        result = json.loads(raw)
        if not isinstance(result, dict):
            raise ValueError('Expected a model response object')
        return result


def observe_request(client, text):
    stopped = threading.Event()
    samples = []
    failures = []
    started = time.perf_counter_ns()

    def sample():
        while not stopped.is_set() and len(samples) < 80:
            try:
                models = client.request('/api/ps')['models']
                selected = [{name: model.get(name) for name in ('name', 'digest', 'size', 'size_vram')}
                            for model in models]
                samples.append({'elapsedMillis': (time.perf_counter_ns() - started) / 1e6,
                                'availablePhysicalBytes': available_memory(), 'models': selected})
            except Exception:
                failures.append('sample-unavailable')
            stopped.wait(.5)

    observer = threading.Thread(target=sample, daemon=True)
    observer.start()
    try:
        response = client.request('/api/embed', payload(text), timeout=30)
        wall_millis = (time.perf_counter_ns() - started) / 1e6
    finally:
        stopped.set()
        observer.join(timeout=4)
    if observer.is_alive():
        raise RuntimeError('The bounded observer did not finish')
    reviewed = metrics(response)
    return {**reviewed, 'clientWallMillis': wall_millis,
            'clientMinusServerMillis': wall_millis - reviewed['serverTotalMillis'],
            'samples': samples, 'sampleFailures': len(failures)}


def wait_unloaded(client):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        status = client.request('/api/ps')
        if not status['models']:
            return
        if any(model.get('name') != MODEL for model in status['models']):
            raise ValueError('Other model activity was observed; no unload operation is authorized')
        time.sleep(.5)
    raise RuntimeError('The original keep_alive=0 policy has not returned to an unloaded state')


def main():
    parser = argparse.ArgumentParser(description='Bounded existing BGE F16 request diagnosis; no model, index or configuration changes')
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--port', type=int, default=21434)
    parser.add_argument('--case', choices=sorted(CASES), default='short-zh')
    parser.add_argument('--repeats', type=int, choices=(1, 2, 3), default=3)
    parser.add_argument('--run', action='store_true')
    args = parser.parse_args()
    root = Path(subprocess.check_output(['git', 'rev-parse', '--show-toplevel'], text=True).strip()).resolve()
    output = args.output.resolve()
    if output.exists() or output.is_relative_to(root):
        raise ValueError('Use a new evidence directory outside the repository')
    source = Path(__file__).read_bytes()
    client = Client(args.port)
    version = client.request('/api/version')
    model = model_identity(client.request('/api/tags'))
    process = server_identity(args.port)
    require_unloaded(client.request('/api/ps'))
    if available_memory() < MINIMUM_FREE_BYTES:
        raise ValueError('At least 3GiB available host memory is required before diagnosis')
    text = CASES[args.case]
    clock = time.get_clock_info('perf_counter')
    protocol = {'observedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'server': process,
                'version': version, 'model': model,
                'requestPolicy': {name: value for name, value in payload(text).items() if name != 'input'},
                'case': args.case, 'inputSha256': hashlib.sha256(text.encode('utf-8')).hexdigest(),
                'inputCharacters': len(text), 'repeats': args.repeats, 'timeoutSeconds': 30,
                'minimumAvailablePhysicalBytes': MINIMUM_FREE_BYTES, 'evidenceLimitBytes': EVIDENCE_LIMIT,
                'requestClock': {'implementation': clock.implementation, 'resolutionSeconds': clock.resolution},
                'toolSha256': hashlib.sha256(source).hexdigest(), 'diagnosticOnly': True,
                'limitations': ['Three or fewer synthetic requests do not establish P95, capacity or answer quality',
                                'Non-load time includes tokenization, inference and other server work; it is not pure CPU time',
                                'Model status reports allocation estimates, not process RSS or complete CPU accounting',
                                'The Agent queue and same-model concurrent callers are not observable here',
                                'No explicit unload request, download, new server, index write or configuration change is performed']}
    print(json.dumps(protocol, ensure_ascii=False, indent=2), flush=True)
    if not args.run:
        return 0
    protocol_bytes = (json.dumps(protocol, ensure_ascii=False, indent=2) + '\n').encode('utf-8')
    if len(source) + len(protocol_bytes) >= EVIDENCE_LIMIT:
        raise ValueError('Frozen source and protocol exceed the evidence budget')
    output.mkdir(parents=True)
    (output / 'worker.py').write_bytes(source)
    (output / 'protocol.json').write_bytes(protocol_bytes)
    result = {'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'rows': [],
              'completed': False, 'diagnosticOnly': True, 'admitted': False}
    try:
        for repeat in range(1, args.repeats + 1):
            require_unloaded(client.request('/api/ps'))
            if available_memory() < MINIMUM_FREE_BYTES:
                raise ValueError('Host memory guard prohibits the next request')
            row = observe_request(client, text)
            row['repeat'] = repeat
            result['rows'].append(row)
            wait_unloaded(client)
            if any(model.get('name') != MODEL or model.get('digest') != protocol['model']['digest']
                   or model.get('size_vram') != 0 for sample in row['samples'] for model in sample['models']):
                raise ValueError('Concurrent or non-CPU model allocation was observed')
            print(json.dumps({name: row[name] for name in ('repeat', 'clientWallMillis', 'serverLoadMillis',
                                                         'serverNonLoadMillis', 'promptTokens')}, ensure_ascii=False), flush=True)
        result['completed'] = True
    except Exception as error:
        result['failureType'] = type(error).__name__
    finally:
        result['completedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        try:
            result['serverIdentityUnchanged'] = server_identity(args.port) == process
            result['versionAndModelUnchanged'] = (client.request('/api/version') == version
                and model_identity(client.request('/api/tags')) == model)
            result['unloadedAtEnd'] = not client.request('/api/ps')['models']
        except Exception:
            result['finalStateUnavailable'] = True
        result['completed'] = (result['completed'] and result.get('serverIdentityUnchanged')
                               and result.get('versionAndModelUnchanged') and result.get('unloadedAtEnd')) is True
        encoded = json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False).encode('utf-8')
        if len(source) + len(protocol_bytes) + len(encoded) + 1 > EVIDENCE_LIMIT:
            raise RuntimeError('Bounded diagnostic evidence exceeded its budget')
        (output / 'result.json').write_bytes(encoded + b'\n')
    print(json.dumps({'result': str(output / 'result.json'), 'completed': result['completed'],
                      'requests': len(result['rows']), 'diagnosticOnly': True, 'admitted': False}, ensure_ascii=False))
    return 0 if result['completed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
