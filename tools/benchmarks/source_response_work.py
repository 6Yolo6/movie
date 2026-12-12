"""Count repeated response decoding in the cached source; no real upstream, SQL or publication."""
import contextlib
import hashlib
import importlib
import io
import json
import os
from pathlib import Path
import sys
from unittest.mock import patch

import requests


SOURCE = Path('/app/gying_crawler.py')


class CountedResponse(requests.Response):
    def __init__(self, payload, content_type='text/html; charset=utf-8', status=200):
        super().__init__()
        self._content = payload
        self._content_consumed = True
        self.encoding = 'utf-8'
        self.status_code = status
        self.headers['Content-Type'] = content_type
        self.decode_calls = 0
        self.decoded_bytes = 0
        self.close_calls = 0

    @property
    def text(self):
        self.decode_calls += 1
        self.decoded_bytes += len(self.content)
        return super().text

    def close(self):
        self.close_calls += 1
        return super().close()


class Session:
    def __init__(self, responses):
        self.responses = iter(responses)
        self.calls = 0

    def get(self, *arguments, **keywords):
        self.calls += 1
        return next(self.responses)


def main():
    if hashlib.sha256(SOURCE.read_bytes()).hexdigest() != os.environ['FIXTURE_SOURCE_SHA256']:
        raise ValueError('The cached source SHA differs')
    sys.path.insert(0, '/app')
    source = importlib.import_module('gying_crawler')
    fixtures = {
        'html-success': [(b'<html><body>' + '公开片库内容'.encode() * 5000 + b'</body></html>', 'text/html; charset=utf-8', 200)],
        'json-success': [(json.dumps({'items': [{'title': '公开片库内容'}]}, ensure_ascii=False).encode(), 'application/json', 200)],
        'json-pow-retry': [(b'{"code":419}', 'application/json', 419), (b'<html>good</html>', 'text/html', 200)],
        'html-pow-retry': [(b'<html>powSolve()</html>', 'text/html', 200), (b'<html>good</html>', 'text/html', 200)],
        'login-pow-retry': [('未登录，访问受限'.encode(), 'text/html', 200),
            (b'{"code":419}', 'application/json', 419), (b'<html>good</html>', 'text/html', 200)],
        'pow-failure': [(b'<html>powSolve()</html>', 'text/html', 200)],
        'login-failure': [('未登录，访问受限'.encode(), 'text/html', 200)],
    }
    rows = []
    for name, values in fixtures.items():
        responses = [CountedResponse(*value) for value in values]
        session = Session(responses)
        log = io.StringIO()
        with patch.object(source, 'get_site_session', return_value=session), patch.object(source, 'wait_for_site_request_slot'), \
                patch.object(source, '_SITE_SESSION', session), patch.object(source, '_SITE_SESSION_WARMED', False), \
                patch.object(source, '_ensure_browser_pow', return_value=name != 'pow-failure') as pow_probe, \
                patch.object(source, '_ensure_site_login', return_value=name != 'login-failure') as login_probe, \
                contextlib.redirect_stdout(log):
            returned = source.site_get('https://fixture.invalid/catalog', timeout=3)
            result = dict(case=name, sessionCalls=session.calls, powCalls=pow_probe.call_count,
                loginCalls=login_probe.call_count, warmed=source._SITE_SESSION_WARMED,
                resultStatus=returned.status_code, resultSha256=hashlib.sha256(returned.content).hexdigest(),
                responseDecodeCalls=[response.decode_calls for response in responses],
                responseDecodedBytes=[response.decoded_bytes for response in responses],
                closesBeforeCaller=[response.close_calls for response in responses])
            returned.close()
            result['closesAfterCaller'] = [response.close_calls for response in responses]
        rows.append(result)
    report = dict(schema=1, sourceSha256=os.environ['FIXTURE_SOURCE_SHA256'],
        workerSha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(), requestsVersion=requests.__version__,
        rows=rows, externalCalls=0, countOnly=True, productionReady=False,
        limitations=['Real requests.Response decoding with fixed UTF-8 fixtures; no timing or production CPU claim',
            'Only site_get authentication probes; downstream parsing, site_post and actual TLS remain separate'])
    Path('/results/response-work.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(dict(cases=len(rows), sourceSha256=report['sourceSha256'], productionReady=False)))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
