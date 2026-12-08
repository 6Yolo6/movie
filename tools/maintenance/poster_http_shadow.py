#!/usr/bin/env python3
"""Compare the existing image representations through isolated capped MinIO/Java/nginx services."""
import argparse
import datetime as dt
import email.utils
import hashlib
import http.client
import json
import math
import os
from pathlib import Path
import re
import secrets
import statistics
import subprocess
import time
import urllib.parse
import uuid


KIND = 'poster-http-shadow'


def command(arguments, timeout=120):
    observed = subprocess.run(arguments, capture_output=True, timeout=timeout)
    if observed.returncode:
        raise RuntimeError('Shadow command failed: ' + arguments[0] + '; ' + observed.stderr.decode('utf-8', errors='replace')[-1500:])
    return observed.stdout.decode('utf-8').strip()


def inspect(identifier):
    return json.loads(command(['docker', 'inspect', identifier]))[0]


def owned(identifier, run_id):
    facts = inspect(identifier)
    if facts['Id'] != identifier or facts['Config']['Labels'].get('com.gying.fixture') != KIND or facts['Config']['Labels'].get('com.gying.fixture.run') != run_id:
        raise RuntimeError('Shadow container ownership mismatch')
    return facts


PREPARE = r'''
import json, os, time, urllib.request
from pathlib import Path
from minio import Minio
from crawler.poster_files import FilePosterStore

if Path('/poster-copy/.copy-run-id').read_text() != os.environ['POSTER_COPY_RUN_ID']:
    raise RuntimeError('Verification volume ownership mismatch')
endpoint = os.environ['SHADOW_MINIO_ENDPOINT']
client = Minio(endpoint, secure=False, access_key=os.environ['SHADOW_ACCESS'], secret_key=os.environ['SHADOW_SECRET'])
for attempt in range(60):
    try:
        if urllib.request.urlopen('http://' + endpoint + '/minio/health/ready', timeout=1).status == 200:
            break
    except Exception:
        time.sleep(0.2)
else:
    raise RuntimeError('Isolated MinIO did not become ready')
client.make_bucket('gying')
client.set_bucket_policy('gying', json.dumps({'Version':'2012-10-17','Statement':[{'Effect':'Allow','Principal':'*','Action':['s3:GetObject'],'Resource':['arn:aws:s3:::gying/*']}]}))
store = FilePosterStore('/poster-copy/data')
samples = json.loads(Path('/work/samples.json').read_text())
for row in samples:
    with store.open(row['key']) as image:
        image.verify()
        client.put_object('gying', row['key'], image.stream, image.metadata['bytes'], content_type=image.metadata['contentType'])
Path('/work/fixture-prepared.json').write_text(json.dumps({'objects':len(samples),'bytes':sum(row['bytes'] for row in samples),'privateProbe':'not-created'}))
'''


NGINX = r'''
pid /tmp/nginx.pid;
worker_processes 1;
error_log /dev/stderr warn;
events { worker_connections 256; }
http {
    include /etc/nginx/mime.types;
    client_body_temp_path /tmp/client;
    proxy_temp_path /tmp/proxy;
    fastcgi_temp_path /tmp/fastcgi;
    uwsgi_temp_path /tmp/uwsgi;
    scgi_temp_path /tmp/scgi;
    proxy_cache_path /tmp/media levels=1:2 keys_zone=media_cache:2m max_size=32m inactive=1h;
    upstream minio { server minio:9000; keepalive 16; }
    upstream files { server files:8880; keepalive 16; }
    access_log off;
    server {
        listen 8080;
        location ~* ^/minio/((?:mv|tv|ac|tmdb|manual)/[a-z0-9_./-]+\.(?:avif|webp|jpg|jpeg|png|gif))$ {
            set $image_key $1;
            set $args "";
            proxy_pass http://minio/gying/$image_key;
            include /etc/nginx/media-common.conf;
        }
        location ~* ^/files/((?:mv|tv|ac|tmdb|manual)/[a-z0-9_./-]+\.(?:avif|webp|jpg|jpeg|png|gif))$ {
            set $image_key $1;
            set $args "";
            proxy_pass http://files/media/$image_key;
            include /etc/nginx/media-common.conf;
        }
        location = /fixture/ready { proxy_pass http://files; }
        location = /fixture/metrics { proxy_pass http://files; }
        location / { return 404; }
    }
}
'''

MEDIA_COMMON = r'''
limit_except GET HEAD { deny all; }
proxy_http_version 1.1;
proxy_set_header Connection "";
proxy_set_header Authorization "";
proxy_set_header Cookie "";
proxy_hide_header Set-Cookie;
proxy_cache media_cache;
proxy_cache_key "$uri";
proxy_cache_bypass $http_x_fixture_bypass;
proxy_cache_valid 200 1h;
proxy_cache_valid 404 1m;
proxy_cache_lock on;
proxy_cache_use_stale error timeout updating http_500 http_502 http_503 http_504;
add_header Cache-Control "public, max-age=86400, stale-while-revalidate=604800" always;
add_header X-Content-Type-Options nosniff always;
add_header X-Cache $upstream_cache_status always;
add_header X-Fixture-Upstream $upstream_addr always;
'''


def choose_samples(rows, count):
    if not 25 <= count <= 80:
        raise ValueError('Sample count must remain within the fixed 25–80 budget')
    eligible = [row for row in rows if 0 < row['bytes'] <= 2 * 1024 * 1024
                and re.fullmatch(r'(?:mv|tv|ac|tmdb|manual)/(?:[a-z0-9_.-]+/)*[a-z0-9_.-]+\.(?:avif|webp|jpg|jpeg|png|gif)', row['key'], re.IGNORECASE)
                and not any(part in ('.', '..') for part in row['key'].split('/'))]
    groups = {}
    for row in eligible:
        groups.setdefault(row['key'].split('/', 1)[0], []).append(row)
    selected = {}
    for values in groups.values():
        ordered = sorted(values, key=lambda row: (row['bytes'], row['key']))
        for fraction in (0, 0.25, 0.5, 0.75, 1):
            row = ordered[round((len(ordered) - 1) * fraction)]
            selected[row['key']] = row
    candidates = sorted(eligible, key=lambda row: hashlib.sha256(row['key'].encode()).hexdigest())
    for row in candidates:
        if len(selected) >= count:
            break
        if 0 < row['bytes'] <= 2 * 1024 * 1024 and row['key'] not in selected:
            selected[row['key']] = row
    result = sorted(selected.values(), key=lambda row: row['key'])
    if len(result) != count or sum(row['bytes'] for row in result) > 24 * 1024 * 1024:
        raise ValueError('Sample set exceeds fixed object or byte budget')
    return result


def implementation_hash(directory):
    selected = sorted([*directory.glob('FilePosterStore*.class'), *directory.glob('FilePosterController*.class')])
    if not selected:
        raise FileNotFoundError('Compile the existing poster implementation before shadow testing')
    digest = hashlib.sha256()
    for path in selected:
        digest.update(path.name.encode())
        digest.update(path.read_bytes())
    return digest.hexdigest()


def request(connection, route, row=None, method='GET', headers=None):
    key = '' if row is None else urllib.parse.quote(row['key'], safe='/-_.~')
    epoch_millis = time.time_ns() // 1_000_000
    started = time.perf_counter()
    connection.request(method, '/' + route + ('/' + key if key else ''), headers=headers or {})
    response = connection.getresponse()
    body = response.read()
    return {'status': response.status, 'headers': {name.lower(): value for name, value in response.getheaders()},
            'body': body, 'millis': (time.perf_counter() - started) * 1000, 'epochMillis': epoch_millis}


def assert_image(response, row, method='GET'):
    expected = row['representation']
    if response['status'] != 200 or response['headers'].get('etag', '').strip('"') != expected['etag'] or response['headers'].get('content-type') != expected['contentType']:
        raise RuntimeError('Shadow source headers or status differ from verified object manifest')
    if method == 'HEAD':
        if response['body'] or int(response['headers']['content-length']) != row['bytes']:
            raise RuntimeError('Shadow HEAD representation differs')
    elif len(response['body']) != row['bytes'] or hashlib.sha256(response['body']).hexdigest() != row['sha256']:
        raise RuntimeError('Shadow source body differs from verified original bytes')


def assert_partial_image(response, row, original, start, end):
    expected = row['representation']
    if response['status'] != 206 or response['headers'].get('etag', '').strip('"') != expected['etag'] or response['headers'].get('content-type') != expected['contentType']:
        raise RuntimeError('Shadow partial image headers or status differ')
    if response['headers'].get('content-range') != f'bytes {start}-{end}/{row["bytes"]}' or response['body'] != original[start:end + 1]:
        raise RuntimeError('Shadow partial image range or bytes differ')
    if int(response['headers'].get('content-length', '-1')) != end - start + 1:
        raise RuntimeError('Shadow partial image length differs')


def assert_not_modified(response, row):
    if response['status'] != 304 or response['body'] or response['headers'].get('etag', '').strip('"') != row['representation']['etag']:
        raise RuntimeError('Shadow conditional image status, body or validator differs')


def assert_source_mtime(response, row):
    observed = email.utils.parsedate_to_datetime(response['headers']['last-modified'])
    if int(observed.timestamp()) != row['representation']['modifiedMillis'] // 1000:
        raise RuntimeError('Shadow source modification time differs from verified manifest')


def fixture_aliases(run_id):
    if not re.fullmatch('[0-9a-f]{12}', run_id):
        raise ValueError('Fixture aliases require a unique run ID')
    return {role: 'fixture-' + role + '-' + run_id for role in ('minio', 'files', 'proxy')}


def assert_upstream(response, endpoint):
    if response['headers'].get('x-fixture-upstream') != endpoint:
        raise RuntimeError('Shadow response did not come from its verified origin endpoint')


def stats(identifier):
    observed = json.loads(command(['docker', 'stats', '--no-stream', '--format', 'json', identifier]))
    return {name: observed[name] for name in ('MemUsage', 'CPUPerc', 'PIDs')}


def validate_workload(count, repetitions, warmup_rounds, include_source):
    if not 25 <= count <= 80 or not 1 <= repetitions <= 16 or not 0 <= warmup_rounds <= 3:
        raise ValueError('Keep 25–80 objects, 1–16 repetitions and 0–3 warmup rounds')
    if include_source and (repetitions != 1 or warmup_rounds != 0):
        raise ValueError('Expanded workloads must not read the live production source')


def parse_cgroup(text):
    sections = {}
    section = None
    for line in text.splitlines():
        if line.startswith('[') and line.endswith(']'):
            section = line[1:-1]
            sections[section] = {}
        elif line.strip():
            if section is None:
                raise ValueError('Cgroup metrics must have explicit sections')
            parts = line.split()
            if len(parts) == 1:
                sections[section] = int(parts[0])
            elif len(parts) == 2:
                sections[section][parts[0]] = int(parts[1])
            else:
                raise ValueError('Unexpected cgroup metric format')
    if set(sections) != {'cpu.stat', 'memory.current', 'memory.peak', 'memory.events'}:
        raise ValueError('Required cgroup metric is missing')
    return sections


def cgroup_metrics(identifier, run_id):
    owned(identifier, run_id)
    script = 'for metric in cpu.stat memory.current memory.peak memory.events; do printf "\\n[%s]\\n" "$metric"; cat "/sys/fs/cgroup/$metric" || exit 1; done'
    return parse_cgroup(command(['docker', 'exec', identifier, '/bin/sh', '-c', script]))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--copy', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--libraries', type=Path, required=True)
    parser.add_argument('--samples', type=int, default=40)
    parser.add_argument('--repetitions', type=int, default=1, help='Repeat the fixed sample set 1–16 times in each of three measured batches; expanded loads are fixture-only')
    parser.add_argument('--warmup-rounds', type=int, default=0, help='Run 0–3 untimed sample rounds per fixture origin before measurement')
    parser.add_argument('--diagnostics', action='store_true', help='Record bounded fixture-only Java GC/safepoint logs and a 16 MiB JFR; diagnostic timings are not the uninstrumented baseline')
    parser.add_argument('--include-source', action='store_true', help='Also GET the existing source image namespace; no production configuration changes')
    parser.add_argument('--minio-native-volume', action='store_true', help='Use a newly labelled native fixture volume rather than tmpfs for the capped MinIO origin')
    arguments = parser.parse_args()
    try:
        validate_workload(arguments.samples, arguments.repetitions, arguments.warmup_rounds, arguments.include_source)
    except ValueError as failure:
        parser.error(str(failure))
    repo = Path(command(['git', 'rev-parse', '--show-toplevel'])).resolve()
    copy = arguments.copy.resolve(strict=True)
    receipt = json.loads((copy / 'result.json').read_text(encoding='utf-8'))
    if receipt.get('complete') is not True or receipt.get('productionChanged') is not False or receipt.get('sourceReadOnly') is not True or not re.fullmatch('[0-9a-f]{12}', receipt.get('runId', '')):
        raise RuntimeError('Completed original image copy is required')
    volume = receipt['verificationVolume']
    facts = json.loads(command(['docker', 'volume', 'inspect', volume]))[0]
    if facts['Labels'].get('com.gying.fixture') != 'poster-verification-copy' or facts['Labels'].get('com.gying.fixture.run') != receipt['runId']:
        raise RuntimeError('Verification volume ownership mismatch')
    rows = json.loads((copy / 'object-manifest.json').read_text(encoding='utf-8'))
    samples = choose_samples(rows, arguments.samples)
    if any(row['representation']['headers'] or '-' in row['representation']['etag'] for row in samples):
        raise RuntimeError('Sample includes extended source metadata or multipart ETags; fixture population must be extended first')
    output = arguments.output.resolve()
    if output == repo or output.is_relative_to(repo) or output.exists():
        raise ValueError('Choose a new HTTP shadow output directory outside the workspace')
    output.mkdir(parents=True)
    libraries = arguments.libraries.resolve(strict=True)
    compiled_store = repo / 'backend/target/classes/com/gying/movie/service/impl'
    compiled_controller = repo / 'backend/target/classes/com/gying/movie/controller'
    before_hashes = {'store': implementation_hash(compiled_store), 'controller': implementation_hash(compiled_controller),
                     'javaProbe': hashlib.sha256((repo / 'tools/benchmarks/PosterHttpShadow.java').read_bytes()).hexdigest(),
                     'shadowTool': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                     'sourceManifest': hashlib.sha256((copy / 'object-manifest.json').read_bytes()).hexdigest()}
    java = arguments.java.resolve(strict=True)
    javac = java.with_name('javac.exe' if os.name == 'nt' else 'javac')
    command([str(javac), '-encoding', 'UTF-8', '-cp', os.pathsep.join([str(repo / 'backend/target/classes'), str(libraries / '*')]),
             '-d', str(output / 'classes'), str(repo / 'tools/benchmarks/PosterHttpShadow.java')])
    run_id = uuid.uuid4().hex[:12]
    aliases = fixture_aliases(run_id)
    nginx_config = NGINX.replace('server minio:9000;', 'server ' + aliases['minio'] + ':9000;').replace('server files:8880;', 'server ' + aliases['files'] + ':8880;')
    source_before = None
    source_network = None
    if arguments.include_source:
        source_before = inspect('minio-server')
        if not source_before['State']['Running'] or not any(port['HostPort'] == '9000' for port in source_before['HostConfig']['PortBindings'].get('9000/tcp', [])):
            raise RuntimeError('Existing source MinIO must be running on the expected local port')
        proxy_before = inspect('gying-movie-nginx-1')
        shared = sorted(set(source_before['NetworkSettings']['Networks']) & set(proxy_before['NetworkSettings']['Networks']) - {'bridge'})
        if len(shared) != 1:
            raise RuntimeError('Unambiguous existing nginx-to-MinIO network is required for comparable observational reads')
        source_network = shared[0]
        address = source_before['NetworkSettings']['Networks'][source_network]['IPAddress']
        if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+', address):
            raise RuntimeError('Source does not have a stable observed IPv4 address')
        source_route = r'''
        location ~* ^/source/((?:mv|tv|ac|tmdb|manual)/[a-z0-9_./-]+\.(?:avif|webp|jpg|jpeg|png|gif))$ {
            set $image_key $1;
            set $args "";
            proxy_pass http://source/gying/$image_key;
            include /etc/nginx/media-common.conf;
        }
'''
        nginx_config = nginx_config.replace('upstream files {', 'upstream source { server ' + address + ':9000; keepalive 16; }\n    upstream files {')
        nginx_config = nginx_config.replace('location = /fixture/ready', source_route + '\n        location = /fixture/ready')
    for name, text in [('nginx.conf', nginx_config), ('media-common.conf', MEDIA_COMMON), ('prepare.py', PREPARE)]:
        (output / name).write_text(text, encoding='utf-8')
    (output / 'samples.json').write_text(json.dumps(samples, ensure_ascii=False), encoding='utf-8')
    images = {name: inspect(container)['Image'] for name, container in [('source', 'gying-movie-gying-source-1'), ('minio', 'minio-server'), ('nginx', 'gying-movie-nginx-1')]}
    images['java'] = command(['docker', 'image', 'inspect', 'maven:3.9-eclipse-temurin-17', '--format', '{{.Id}}'])
    network = KIND + '-' + run_id
    network_created = False
    created = []
    native_volume = None
    report = {'runId': run_id, 'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'productionChanged': False,
              'cutoverApproved': False, 'samples': len(samples), 'sampleBytes': sum(row['bytes'] for row in samples), 'images': images,
              'limits': {'originCpu': 1, 'originMemoryBytes': 256 * 1024 * 1024, 'javaHeapMax': 128 * 1024 * 1024, 'nginxMemoryBytes': 64 * 1024 * 1024},
              'workload': {'batches': 3, 'sampleRepetitionsPerBatch': arguments.repetitions, 'imagesPerMeasuredBatchAndMode': len(samples) * arguments.repetitions,
                           'untimedWarmupRounds': arguments.warmup_rounds, 'diagnosticsEnabled': arguments.diagnostics},
              'sourceCommit': command(['git', 'rev-parse', 'HEAD']), 'implementationSha256': before_hashes,
              'fixtureAliases': aliases,
              'limitations': ['Isolated image origins only; excludes full backend, user/API tasks, production RAM and actual traffic mix',
                              'MinIO fixture uses tmpfs while file origin reads native verification data; not a controlled storage-medium comparison',
                              'No OS page cache drop, external network or production service configuration changes',
                              'Serialized representative image samples do not establish concurrent capacity or a production traffic P95']}
    if arguments.diagnostics:
        report['limitations'].append('GC/safepoint logging and JFR add diagnostic overhead; compare with a separate uninstrumented run')
    if source_before is not None:
        report['existingSourceReadOnly'] = True
        report['existingSourceImage'] = source_before['Image']
        report['limitations'].append('Existing source MinIO retains its real 9P mounts and resource limits; source comparison is observational, not a controlled CPU/memory-cap experiment')
        report['sourceReadNetwork'] = 'existing nginx-to-MinIO network; temporary observer attached without changing running services'
    if arguments.minio_native_volume:
        report['limitations'] = [item for item in report['limitations'] if 'MinIO fixture uses tmpfs' not in item]
        report['fixtureMinioStorage'] = 'newly labelled native volume; removed after owned fixture validation'
    else:
        report['fixtureMinioStorage'] = 'tmpfs'
    try:
        command(['docker', 'network', 'create', '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id, network])
        network_created = True
        common = ['--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id,
                  '--pull', 'never', '--network', network, '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
                  '--user', '10001:10001', '--cpus', '1', '--memory', '256m', '--pids-limit', '128']
        access = 'fixture-operator'
        secret = secrets.token_hex(24)
        data_mount = ['--tmpfs', '/data:rw,nosuid,size=64m,uid=10001,gid=10001,mode=0700']
        if arguments.minio_native_volume:
            candidate_volume = KIND + '-data-' + run_id
            if subprocess.run(['docker', 'volume', 'inspect', candidate_volume], capture_output=True).returncode == 0:
                raise RuntimeError('Native fixture volume must be new')
            command(['docker', 'volume', 'create', '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id, candidate_volume])
            native_volume = candidate_volume
            data_mount = ['--mount', 'type=volume,source=' + native_volume + ',target=/data']
            initialize = command(['docker', 'create', *common, '--user', '0:0', '--cap-add', 'CHOWN', '--cap-add', 'FOWNER', *data_mount,
                                  images['source'], 'python', '-c', 'import os; os.chown("/data",10001,10001); os.chmod("/data",0o700)'])
            created.append(initialize)
            owned(initialize, run_id)
            command(['docker', 'start', initialize])
            if command(['docker', 'wait', initialize]) != '0':
                raise RuntimeError('Native MinIO fixture volume initialization failed')
        origin = command(['docker', 'create', *common, '--network-alias', aliases['minio'], *data_mount,
                          '--tmpfs', '/tmp:rw,nosuid,size=16m,mode=1777', '--env', 'MINIO_ROOT_USER=' + access, '--env', 'MINIO_ROOT_PASSWORD=' + secret,
                          '--env', 'MINIO_BROWSER=off', images['minio'], 'server', '/data', '--address', ':9000'])
        created.append(origin)
        owned(origin, run_id)
        command(['docker', 'start', origin])
        prepare = command(['docker', 'create', *common, '--mount', 'type=volume,source=' + volume + ',target=/poster-copy',
                           '--mount', 'type=bind,source=' + str(repo / 'crawler') + ',target=/workspace/crawler,readonly',
                           '--mount', 'type=bind,source=' + str(output) + ',target=/work', '--workdir', '/workspace',
                           '--env', 'PYTHONPATH=/workspace', '--env', 'POSTER_COPY_RUN_ID=' + receipt['runId'],
                           '--env', 'SHADOW_MINIO_ENDPOINT=' + aliases['minio'] + ':9000',
                           '--env', 'SHADOW_ACCESS=' + access, '--env', 'SHADOW_SECRET=' + secret,
                           images['source'], 'python', '/work/prepare.py'])
        created.append(prepare)
        owned(prepare, run_id)
        command(['docker', 'start', prepare])
        if command(['docker', 'wait', prepare], timeout=120) != '0':
            raise RuntimeError('Shadow MinIO population failed')
        diagnostic_arguments = ['-Xlog:gc*,safepoint:file=/work/java-gc.log:time,uptimemillis,level,tags:filecount=1,filesize=4m',
                                '-XX:StartFlightRecording=filename=/work/file-reader.jfr,settings=profile,dumponexit=true,maxsize=16m'] if arguments.diagnostics else []
        files = command(['docker', 'create', *common, '--network-alias', aliases['files'], '--tmpfs', '/tmp:rw,nosuid,size=32m,mode=1777',
                         '--mount', 'type=volume,source=' + volume + ',target=/poster-copy',
                         '--mount', 'type=bind,source=' + str(output) + ',target=/work',
                         '--mount', 'type=bind,source=' + str(repo / 'backend/target/classes') + ',target=/backend-classes,readonly',
                         '--mount', 'type=bind,source=' + str(libraries) + ',target=/libraries,readonly', images['java'],
                         'java', '-Xms32m', '-Xmx128m', '-XX:ActiveProcessorCount=1', '-Dfile.encoding=UTF-8', *diagnostic_arguments,
                         '-cp', '/work/classes:/backend-classes:/libraries/*', 'com.gying.movie.service.impl.PosterHttpShadow', receipt['runId']])
        created.append(files)
        owned(files, run_id)
        command(['docker', 'start', files])
        nginx = command(['docker', 'create', *common, '--network-alias', aliases['proxy'], '--memory', '64m', '--user', '101:101',
                         '--tmpfs', '/tmp:rw,nosuid,size=48m,mode=1777', '-p', '127.0.0.1::8080',
                         '--mount', 'type=bind,source=' + str(output / 'nginx.conf') + ',target=/etc/nginx/nginx.conf,readonly',
                         '--mount', 'type=bind,source=' + str(output / 'media-common.conf') + ',target=/etc/nginx/media-common.conf,readonly',
                         images['nginx'], 'nginx', '-g', 'daemon off;'])
        created.append(nginx)
        owned(nginx, run_id)
        if source_network is not None:
            command(['docker', 'network', 'connect', source_network, nginx])
        command(['docker', 'start', nginx])
        facts = owned(nginx, run_id)
        port = facts['NetworkSettings']['Ports']['8080/tcp'][0]['HostPort']
        connection = http.client.HTTPConnection('127.0.0.1', int(port), timeout=10)
        for attempt in range(80):
            try:
                response = request(connection, 'fixture/ready')
                if response['status'] == 200:
                    break
            except (OSError, http.client.HTTPException):
                connection.close()
            time.sleep(0.2)
        else:
            raise RuntimeError('Shadow Java HTTP origin did not become ready')
        report['javaBeforeImages'] = json.loads(request(connection, 'fixture/metrics')['body'])
        upstreams = {'minio': owned(origin, run_id)['NetworkSettings']['Networks'][network]['IPAddress'] + ':9000',
                     'files': owned(files, run_id)['NetworkSettings']['Networks'][network]['IPAddress'] + ':8880'}
        if source_before is not None:
            upstreams['source'] = source_before['NetworkSettings']['Networks'][source_network]['IPAddress'] + ':9000'
        report['verifiedUpstreams'] = upstreams
        parity = []
        all_routes = ('minio', 'files', 'source') if arguments.include_source else ('minio', 'files')
        for route in all_routes:
            for row in samples:
                response = request(connection, route, row, headers={'X-Fixture-Bypass': '1'})
                assert_upstream(response, upstreams[route])
                assert_image(response, row)
                if route != 'minio':
                    assert_source_mtime(response, row)
                if response['headers'].get('x-cache') != 'BYPASS':
                    raise RuntimeError('Origin measurement did not bypass the nginx cache')
            row = samples[0]
            assert_image(request(connection, route, row, 'HEAD', {'X-Fixture-Bypass': '1'}), row, 'HEAD')
            original = request(connection, route, row, headers={'X-Fixture-Bypass': '1'})
            assert_image(original, row)
            validator = '"' + row['representation']['etag'] + '"'
            for headers in ({'If-None-Match': validator}, {'If-Modified-Since': original['headers']['last-modified']}):
                assert_not_modified(request(connection, route, row, headers=dict(headers, **{'X-Fixture-Bypass': '1'})), row)
            for headers in ({'Range': 'bytes=1-3'}, {'Range': 'bytes=1-3', 'If-Range': validator}):
                assert_partial_image(request(connection, route, row, headers=dict(headers, **{'X-Fixture-Bypass': '1'})), row, original['body'], 1, 3)
            assert_image(request(connection, route, row, headers={'Range': 'bytes=1-3', 'If-Range': '"other"', 'X-Fixture-Bypass': '1'}), row)
            parity.append({'route': route, 'originalBytes': True, 'originalMimeAndEtag': True, 'head': True,
                           'conditional': True, 'rangeBodyAndHeaders': True, 'ifRangeFallback': True, 'sourceMtime': route != 'minio'})
        report['parity'] = parity
        for iteration in range(arguments.warmup_rounds):
            for route in all_routes:
                for row in samples:
                    assert_image(request(connection, route, row, headers={'X-Fixture-Bypass': '1'}), row)
        measured_samples = samples * arguments.repetitions
        report['originsBeforeMeasurement'] = {'minio': cgroup_metrics(origin, run_id), 'files': cgroup_metrics(files, run_id)}
        report['javaBeforeMeasurement'] = json.loads(request(connection, 'fixture/metrics')['body'])
        timings = []
        for iteration in range(3):
            routes = all_routes if iteration % 2 == 0 else tuple(reversed(all_routes))
            for route in routes:
                misses = []
                miss_epochs = []
                identifier = files if route == 'files' else origin if route == 'minio' else None
                before_metrics = cgroup_metrics(identifier, run_id) if identifier is not None else None
                java_before = json.loads(request(connection, 'fixture/metrics')['body']) if route == 'files' else None
                for row in measured_samples:
                    response = request(connection, route, row, headers={'X-Fixture-Bypass': '1'})
                    assert_upstream(response, upstreams[route])
                    assert_image(response, row)
                    misses.append(response['millis'])
                    miss_epochs.append(response['epochMillis'])
                after_misses = cgroup_metrics(identifier, run_id) if identifier is not None else None
                java_after_misses = json.loads(request(connection, 'fixture/metrics')['body']) if route == 'files' else None
                for row in samples:
                    assert_image(request(connection, route, row), row)
                hits = []
                for row in measured_samples:
                    response = request(connection, route, row)
                    assert_image(response, row)
                    if response['headers'].get('x-cache') != 'HIT':
                        raise RuntimeError('Warm image request missed the nginx cache')
                    hits.append(response['millis'])
                timings.append({'route': route, 'round': iteration + 1, 'bypassMillis': misses, 'hitMillis': hits, 'bypassEpochMillis': miss_epochs,
                                'originBefore': before_metrics, 'originAfterBypass': after_misses,
                                'javaBefore': java_before, 'javaAfterBypass': java_after_misses})
                print(json.dumps({'route': route, 'round': iteration + 1, 'bypassMedianMs': statistics.median(misses), 'hitMedianMs': statistics.median(hits)}), flush=True)
        report['timings'] = timings
        report['metrics'] = {}
        for route in all_routes:
            report['metrics'][route] = {}
            for name in ('bypassMillis', 'hitMillis'):
                values = sorted(value for row in timings if row['route'] == route for value in row[name])
                report['metrics'][route][name] = {'samples': len(values), 'medianMs': statistics.median(values),
                                                 'sample95thMs': values[math.ceil(len(values) * 0.95) - 1], 'maxMs': max(values)}
        report['cgroupAfter'] = {'minio': stats(origin), 'java': stats(files), 'nginx': stats(nginx)}
        report['originsAfterMeasurement'] = {'minio': cgroup_metrics(origin, run_id), 'files': cgroup_metrics(files, run_id)}
        report['javaMetrics'] = json.loads(request(connection, 'fixture/metrics')['body'])
        if implementation_hash(compiled_store) != before_hashes['store'] or implementation_hash(compiled_controller) != before_hashes['controller']:
            raise RuntimeError('Compiled poster implementation changed during the comparison')
        if hashlib.sha256((copy / 'object-manifest.json').read_bytes()).hexdigest() != before_hashes['sourceManifest']:
            raise RuntimeError('Original image manifest changed during the comparison')
        if source_before is not None:
            source_after = inspect('minio-server')
            report['existingSourceRuntimeUnchanged'] = source_before['Id'] == source_after['Id'] and source_before['State']['StartedAt'] == source_after['State']['StartedAt']
            if not report['existingSourceRuntimeUnchanged']:
                raise RuntimeError('Source runtime changed during observational reads')
        connection.close()
        report['passed'] = True
    except Exception as failure:
        report['failureType'] = type(failure).__name__
        report['failure'] = str(failure)
        raise
    finally:
        for identifier in reversed(created):
            facts = owned(identifier, run_id)
            log = subprocess.run(['docker', 'logs', '--tail', '30', identifier], capture_output=True, timeout=15)
            (output / (identifier[:12] + '.log')).write_bytes(log.stdout + log.stderr)
            if facts['State']['Running']:
                command(['docker', 'stop', '--time', '5', identifier])
            command(['docker', 'rm', identifier])
        if network_created:
            facts = json.loads(command(['docker', 'network', 'inspect', network]))[0]
            if facts['Name'] != network or facts['Labels'].get('com.gying.fixture') != KIND or facts['Labels'].get('com.gying.fixture.run') != run_id:
                raise RuntimeError('Shadow network ownership mismatch')
            command(['docker', 'network', 'rm', network])
        if native_volume is not None:
            facts = json.loads(command(['docker', 'volume', 'inspect', native_volume]))[0]
            if facts['Name'] != native_volume or facts['Labels'].get('com.gying.fixture.run') != run_id or facts['Labels'].get('com.gying.fixture') != KIND:
                raise RuntimeError('Native fixture volume ownership mismatch')
            command(['docker', 'volume', 'rm', native_volume])
        report['fixtureContainersAndNetworkRemoved'] = True
        report['verificationVolumeRetained'] = volume
        report['finishedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        (output / 'result.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        print(json.dumps({'output': str(output / 'result.json'), 'passed': report.get('passed', False), 'metrics': report.get('metrics'),
                          'failure': report.get('failure'), 'productionChanged': False}), flush=True)


if __name__ == '__main__':
    main()
