"""Compare one-response local decoding with unchanged source authentication and parsing semantics."""
import hashlib
import importlib
import json
import os
from pathlib import Path
import sys
import time
from unittest.mock import patch

from source_response_work import CountedResponse


def memory():
    result = {}
    for line in Path('/proc/self/status').read_text().splitlines():
        name, _, value = line.partition(':')
        if name in ('VmRSS', 'VmHWM'):
            result[name] = int(value.strip().split()[0]) * 1024
    return result


def run_case(source, name, body, iterations, expected):
    response = CountedResponse(body)

    class RepeatingSession:
        def get(self, *arguments, **keywords):
            return response

    session = RepeatingSession()
    with patch.object(source, 'get_site_session', return_value=session), patch.object(source, 'wait_for_site_request_slot'), \
            patch.object(source, '_SITE_SESSION', session), patch.object(source, '_SITE_SESSION_WARMED', False):
        result = source.fetch_recent_movies(30)
        if result != expected:
            raise ValueError('Complete recent metadata differs from its independent fixture')
        cold_decodes = response.decode_calls
        for _ in range(100):
            if source.fetch_recent_movies(30) != expected:
                raise ValueError('Warm recent metadata differs')
        response.decode_calls = response.decoded_bytes = 0
        initial = memory()
        digest = hashlib.sha256()
        samples = []
        cpu = time.process_time_ns()
        started = time.perf_counter_ns()
        for _ in range(iterations):
            call_start = time.perf_counter_ns()
            value = source.fetch_recent_movies(30)
            samples.append(time.perf_counter_ns() - call_start)
            digest.update(json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode())
        elapsed = time.perf_counter_ns() - started
        cpu = time.process_time_ns() - cpu
        samples.sort()
        return dict(case=name, iterations=iterations, coldDecodeCalls=cold_decodes,
            responseDecodeCalls=response.decode_calls, responseDecodedBytes=response.decoded_bytes,
            bodyBytes=len(body), responseDigestSha256=digest.hexdigest(), elapsedNs=elapsed, processCpuNs=cpu,
            p95Ns=samples[(len(samples) * 95 + 99) // 100 - 1], initialMemory=initial, finalMemory=memory())


def main():
    root = Path('/source/crawler')
    content = (root / 'gying_crawler.py').read_bytes()
    if hashlib.sha256(content).hexdigest() != os.environ['FIXTURE_SOURCE_SHA256']:
        raise ValueError('The exact selected source bytes changed')
    sys.path.insert(0, str(root))
    source = importlib.import_module('gying_crawler')
    groups = [{'ty': 'mv', 't': ['公开太空&amp;样本'], 'i': ['ABCD'], 'a': [[2025]], 'q': [['4K', '1080P']]}]
    segment = '_obj.inlist=' + json.dumps(groups, ensure_ascii=False) + ';_obj.footer={};'
    expected = [{'typeCode': 'mv', 'mid': 'ABCD', 'title': '公开太空&样本', 'year': 2025,
        'qualities': ['4K', '1080P'], 'detailUrl': source.BASE_URL + '/mv/ABCD'}]
    rows = []
    for name, body, outcome in (('small-page', segment.encode(), expected),
            ('large-page', ('<html>' + '公开片库内容'.encode().decode() * 5000 + '</html>' + segment).encode(), expected),
            ('missing-markers', ('<html>' + '公开片库内容' * 5000 + '</html>').encode(), [])):
        rows.append(run_case(source, name, body, 10000 if name == 'small-page' else 2000, outcome))
    report = dict(schema=1, sourceSha256=os.environ['FIXTURE_SOURCE_SHA256'], rows=rows,
        workerSha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(), authenticationFunctionsUnmodified=True,
        actualSiteGetUsed=True, externalCalls=0, productionReady=False,
        limitations=['Fixed UTF-8 source-page fixture; local Session substitute, complete metadata checked before timing',
            'Digest generation and all Python GC/allocation work remain in measured CPU; no subtraction',
            'No production P95/RSS, real upstream, SQL or external publication claim'])
    Path('/results/profile.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(dict(cases=len(rows), productionReady=False)))


if __name__ == '__main__':
    main()
