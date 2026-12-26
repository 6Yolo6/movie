"""Plan-first process startup screening with cached source/publisher images and no external network."""
import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import re
import secrets
import subprocess
import time
import uuid


KIND = 'service-startup-profile'
LABEL = 'com.gying.fixture'
RUN_LABEL = 'com.gying.fixture.run'
SERVICES = {'source': ('gying-movie-gying-source-1', 8091),
            'publisher': ('gying-movie-social-publisher-1', 8093)}
READ_COUNTERS = "cat /sys/fs/cgroup/cpu.stat; printf '\nMEMORY\n'; cat /sys/fs/cgroup/memory.current /sys/fs/cgroup/memory.peak; printf '\nEVENTS\n'; cat /sys/fs/cgroup/memory.events"
PYTHON_PROBE = '''import http.client,json,time
started=time.monotonic();attempts=0
while time.monotonic()-started<20:
 attempts+=1
 try:
  connection=http.client.HTTPConnection('127.0.0.1',8091,timeout=1)
  connection.request('GET','/health',headers={'Connection':'close'})
  response=connection.getresponse();body=response.read(1024);connection.close()
  if response.status!=200 or json.loads(body)!={'ok':True}:raise ValueError('Health contract differs')
  connection=http.client.HTTPConnection('127.0.0.1',8091,timeout=1)
  connection.request('GET','/account',headers={'Connection':'close'})
  rejected=connection.getresponse();rejected.read(1024);connection.close()
  if rejected.status!=401:raise ValueError('Unauthorized response differs')
  print(json.dumps({'healthy':True,'anonymousRejected':True,'attempts':attempts,'observerWaitMillis':(time.monotonic()-started)*1000}));break
 except (ConnectionError,TimeoutError,OSError):time.sleep(.1)
else:raise RuntimeError('Health readiness deadline expired')
'''
NODE_PROBE = '''const http=require('node:http');const started=performance.now();let attempts=0;
function get(path){return new Promise((resolve,reject)=>{const request=http.get({host:'127.0.0.1',port:8093,path,agent:false,headers:{Connection:'close'}},response=>{let size=0;const chunks=[];response.on('data',chunk=>{size+=chunk.length;if(size>1024)request.destroy(new Error('Bounded health response required'));else chunks.push(chunk)});response.on('end',()=>resolve({status:response.statusCode,body:Buffer.concat(chunks).toString()}));response.on('error',reject)});request.setTimeout(1000,()=>request.destroy(new Error('timeout')));request.on('error',reject)})}
(async()=>{while(performance.now()-started<20000){attempts++;try{const health=await get('/health');if(health.status!==200||JSON.stringify(JSON.parse(health.body))!==JSON.stringify({ok:true}))throw new Error('Health contract differs');const denied=await get('/accounts/weibo/session-status');if(denied.status!==401)throw new Error('Unauthorized response differs');console.log(JSON.stringify({healthy:true,anonymousRejected:true,attempts,observerWaitMillis:performance.now()-started}));return}catch(error){if(!['ECONNREFUSED','ECONNRESET','EHOSTUNREACH'].includes(error.code)&&error.message!=='timeout')throw error;await new Promise(resolve=>setTimeout(resolve,100))}}throw new Error('Health readiness deadline expired')})().catch(error=>{console.error(error.message);process.exitCode=1});
'''


def call(arguments, timeout=30):
    observed = subprocess.run(['docker', *arguments], capture_output=True, timeout=timeout)
    if observed.returncode:
        raise RuntimeError('Isolated Docker operation failed: ' + arguments[0])
    return observed.stdout


def identity(name):
    facts = json.loads(call(['inspect', name]))[0]
    if not facts['State']['Running']:
        raise ValueError('The expected production service is not running')
    return {'id': facts['Id'], 'image': facts['Image'], 'startedAt': facts['State']['StartedAt']}


def validate_fixture(facts, identifier, run_id):
    labels = facts.get('Config', {}).get('Labels') or {}
    settings = facts.get('HostConfig', {})
    if (not re.fullmatch('[0-9a-f]{64}', identifier) or not re.fullmatch('[0-9a-f]{12}', run_id)
            or facts.get('Id') != identifier or labels.get(LABEL) != KIND or labels.get(RUN_LABEL) != run_id
            or settings.get('NetworkMode') != 'none' or settings.get('PortBindings')
            or settings.get('Privileged') or not settings.get('ReadonlyRootfs')
            or settings.get('Memory') != 256 * 1024 ** 2 or settings.get('NanoCpus') != 10 ** 9
            or facts.get('Mounts')):
        raise ValueError('Only this owned network-none/tmpfs startup fixture may be controlled')
    return facts


def owned(identifier, run_id):
    return validate_fixture(json.loads(call(['inspect', identifier]))[0], identifier, run_id)


def counters(identifier, run_id):
    owned(identifier, run_id)
    raw = call(['exec', identifier, 'sh', '-ec', READ_COUNTERS]).decode()
    cpu, rest = raw.split('\nMEMORY\n', 1)
    memory, events = rest.split('\nEVENTS\n', 1)
    return {'cpuUsec': int(dict(line.split() for line in cpu.splitlines())['usage_usec']),
            'memoryCurrent': int(memory.splitlines()[0]), 'memoryPeak': int(memory.splitlines()[1]),
            'events': {key: int(value) for key, value in (line.split() for line in events.splitlines())}}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--run', action='store_true')
    args = parser.parse_args()
    production = {role: identity(name) for role, (name, unused_port) in SERVICES.items()}
    for item in production.values():
        image = json.loads(call(['image', 'inspect', item['image']]))[0]
        if any(re.search(r'COOKIE|PASSWORD|SECRET|TOKEN|API_KEY', entry.split('=', 1)[0], re.I)
               and entry.split('=', 1)[-1] for entry in image['Config'].get('Env') or []):
            raise ValueError('Cached image contains private environment values')
    protocol = {'production': production, 'rounds': 3, 'roles': list(SERVICES), 'cpus': 1,
                'memoryBytes': 256 * 1024 ** 2, 'network': 'none', 'hostPorts': [], 'mounts': [],
                'entrypoints': {'source': 'python gying_crawler.py serve', 'publisher': 'node index.mjs'},
                'checks': ['anonymous health returns only ok=true', 'protected anonymous GET is 401', 'idle shutdown exits 0', 'no OOM'],
                'sourceSha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                'limitations': ['Cached-image process startup includes Docker start/exec and observer runtime overhead',
                                'Anonymous health is liveness only; no real DB, sessions, login, crawler, publication or restoration is exercised',
                                'No in-flight request, keep-alive, browser, lease or uncertain-send shutdown contract is proved',
                                'Peak/CPU include the local observer process and are not service-only cold-start measurements',
                                'This cannot establish real duty cycle or approve on-demand service replacement'],
                'productionReady': False}
    print(json.dumps(protocol, ensure_ascii=False, indent=2), flush=True)
    if not args.run:
        return 0
    output = args.output.resolve()
    if output.exists():
        raise ValueError('Refusing to replace prior evidence')
    output.mkdir(parents=True)
    (output / 'protocol.json').write_text(json.dumps(protocol, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    (output / Path(__file__).name).write_bytes(Path(__file__).read_bytes())
    result = {'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(), 'runs': [], 'cleanup': [],
              'productionChanged': None, 'productionReady': False}
    try:
        for iteration in range(1, 4):
            for role in SERVICES:
                run_id = uuid.uuid4().hex[:12]
                token = secrets.token_hex(32)
                variables = {'source': {'GYING_SOURCE_API_TOKEN': token, 'GYING_DB_HOST': '127.0.0.1',
                                       'GYING_DB_NAME': 'startup_fixture', 'GYING_DB_USER': 'fixture-user', 'GYING_DB_PASSWORD': 'fixture-only-not-used'},
                             'publisher': {'SOCIAL_PUBLISHER_TOKEN': token, 'DB_HOST': '127.0.0.1', 'DB_NAME': 'startup_fixture',
                                           'DB_USER': 'fixture-user', 'DB_PASSWORD': 'fixture-only-not-used',
                                           'QQ_CHANNEL_ACCOUNTS_ROOT': '/tmp/qq-empty', 'WEIBO_PROFILE_ROOT': '/tmp/weibo-empty'}}[role]
                command = ['create', '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL',
                           '--security-opt', 'no-new-privileges', '--memory', '256m', '--cpus', '1', '--pids-limit', '64',
                           '--label', LABEL + '=' + KIND, '--label', RUN_LABEL + '=' + run_id,
                           '--tmpfs', '/tmp:rw,noexec,nosuid,size=16m,mode=1777']
                for key, value in variables.items():
                    command += ['--env', key + '=' + value]
                if role == 'source':
                    command += ['--entrypoint', 'python', production[role]['image'], 'gying_crawler.py', 'serve']
                else:
                    command += ['--entrypoint', 'node', production[role]['image'], 'index.mjs']
                identifier = call(command).decode().strip()
                try:
                    owned(identifier, run_id)
                    started = time.monotonic_ns()
                    call(['start', identifier])
                    probe = ['python', '-c', PYTHON_PROBE] if role == 'source' else ['node', '-e', NODE_PROBE]
                    health = json.loads(call(['exec', identifier, *probe]))
                    elapsed = (time.monotonic_ns() - started) / 1e6
                    observed = counters(identifier, run_id)
                    if any(observed['events'].get(key, 0) for key in ('oom', 'oom_kill')):
                        raise RuntimeError('Startup fixture encountered an OOM')
                    started = time.monotonic_ns()
                    call(['stop', '--time', '15', identifier])
                    stop_millis = (time.monotonic_ns() - started) / 1e6
                    facts = owned(identifier, run_id)
                    if facts['State']['Status'] != 'exited' or facts['State']['ExitCode'] != 0 or facts['State']['OOMKilled']:
                        raise RuntimeError('Idle graceful stop did not exit cleanly')
                    row = {'round': iteration, 'role': role, 'fixtureId': identifier,
                           'startupWithObserverMillis': elapsed, 'stopMillis': stop_millis, 'health': health, 'counters': observed}
                    result['runs'].append(row)
                    print(json.dumps(row), flush=True)
                finally:
                    facts = owned(identifier, run_id)
                    if facts['State']['Running']:
                        call(['stop', '--time', '15', identifier])
                    call(['rm', identifier])
                    if call(['ps', '-aq', '--no-trunc', '--filter', 'id=' + identifier]).strip():
                        raise RuntimeError('Startup fixture remains after cleanup')
                    result['cleanup'].append({'id': identifier, 'removed': True})
        if hashlib.sha256(Path(__file__).read_bytes()).hexdigest() != protocol['sourceSha256']:
            raise RuntimeError('Frozen startup tool changed')
        result['completed'] = True
    finally:
        result['productionChanged'] = {role: identity(name) for role, (name, unused_port) in SERVICES.items()} != production
        result['completedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        (output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if result['productionChanged']:
        raise RuntimeError('Production service identity changed')
    print(json.dumps({'result': str(output / 'result.json'), 'completed': result.get('completed'),
                      'productionChanged': result['productionChanged'], 'productionReady': False}), flush=True)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
