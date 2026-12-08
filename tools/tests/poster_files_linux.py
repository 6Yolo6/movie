#!/usr/bin/env python3
"""Opt-in poster storage tests on a uniquely owned native Docker volume; no production state."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET


KIND = 'poster-files-linux'


def run(arguments, timeout=120):
    result = subprocess.run(arguments, capture_output=True, text=True, encoding='utf-8', timeout=timeout)
    if result.returncode:
        raise RuntimeError('Fixture command failed: ' + result.stderr[-1500:])
    return result.stdout.strip()


def owned_container(identifier, run_id):
    facts = json.loads(run(['docker', 'inspect', identifier]))[0]
    if facts['Id'] != identifier or facts['Config']['Labels'].get('com.gying.fixture') != KIND or facts['Config']['Labels'].get('com.gying.fixture.run') != run_id:
        raise RuntimeError('Fixture container ownership mismatch')
    return facts


def owned_volume(name, run_id):
    facts = json.loads(run(['docker', 'volume', 'inspect', name]))[0]
    if facts['Name'] != name or facts['Labels'].get('com.gying.fixture') != KIND or facts['Labels'].get('com.gying.fixture.run') != run_id:
        raise RuntimeError('Fixture volume ownership mismatch')
    return facts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', action='store_true')
    parser.add_argument('--maven-repository', type=Path, default=Path.home() / '.m2/repository')
    arguments = parser.parse_args()
    repo = Path(run(['git', 'rev-parse', '--show-toplevel'])).resolve()
    cache = arguments.maven_repository.resolve(strict=True)
    images = {name: run(['docker', 'image', 'inspect', tag, '--format', '{{.Id}}'])
              for name, tag in [('maven', 'maven:3.9-eclipse-temurin-17'), ('python', 'python:3.12-slim')]}
    for role, container in [('source', 'gying-movie-gying-source-1'), ('minio', 'minio-server')]:
        images[role] = json.loads(run(['docker', 'inspect', container]))[0]['Image']
    print(json.dumps({'mode': 'run' if arguments.run else 'plan-only', 'network': 'none; runners share only fixture loopback', 'productionMounts': [],
                      'nativeVolume': 'uniquely created and label-verified', 'images': images}), flush=True)
    if not arguments.run:
        return
    run_id = uuid.uuid4().hex[:12]
    stage = repo / 'tmp' / (KIND + '-' + run_id)
    if stage.exists() or not stage.resolve().is_relative_to((repo / 'tmp').resolve()):
        raise RuntimeError('Unsafe fixture stage')
    stage.mkdir(parents=True)
    if subprocess.run(['git', 'check-ignore', '--quiet', str(stage)], cwd=repo).returncode:
        raise RuntimeError('Fixture stage must be ignored by Git')
    files = ['backend/pom.xml', 'backend/src/main/java/com/gying/movie/service/impl/FilePosterStore.java',
             'backend/src/main/java/com/gying/movie/controller/FilePosterController.java',
             'backend/src/main/java/com/gying/movie/service/impl/PosterStorageService.java',
             'backend/src/test/java/com/gying/movie/service/impl/FilePosterStoreTest.java',
             'backend/src/test/java/com/gying/movie/service/impl/FilePosterControllerTest.java',
             'backend/src/test/java/com/gying/movie/service/impl/FilePosterStoreLinuxTest.java',
             'backend/src/test/java/com/gying/movie/service/impl/PosterStorageServiceTest.java',
             'backend/src/test/java/com/gying/movie/service/impl/PosterStorageMinioTest.java',
             'backend/src/test/java/com/gying/movie/service/impl/PosterFileInteropTest.java',
             'crawler/gying_crawler.py', 'crawler/poster_files.py', 'crawler/poster_files_fixture.py',
             'crawler/test_gying_crawler.py', 'crawler/test_poster_files.py']
    manifest = []
    for filename in files:
        source = repo / filename
        target = stage / filename
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
        manifest.append({'path': filename, 'sha256': hashlib.sha256(source.read_bytes()).hexdigest()})
    settings = stage / 'settings.xml'
    settings.write_text('<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"><localRepository>/m2</localRepository><offline>true</offline></settings>', encoding='utf-8')
    volume = KIND + '-' + run_id
    run(['docker', 'volume', 'create', '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id, volume])
    owned_volume(volume, run_id)
    created = []
    result = {'runId': run_id, 'productionChanged': False, 'sourceManifest': manifest, 'cleanup': False}
    passed = False
    try:
        common = ['--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id,
                  '--pull', 'never', '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges']
        initializer = run(['docker', 'create', *common, '--network', 'none', '--user', '0:0', '--cap-add', 'CHOWN', '--cap-add', 'FOWNER',
                           '--memory', '64m', '--cpus', '1', '--pids-limit', '64',
                           '--mount', 'type=volume,source=' + volume + ',target=/poster-fixture',
                           images['python'], 'python', '-c',
                           'import os; from pathlib import Path; marker=Path("/poster-fixture/.fixture-run-id"); '
                           'marker.write_text("' + run_id + '"); os.chmod(marker,0o600); os.chown(marker,10001,10001); '
                           'os.chown("/poster-fixture",10001,10001); os.chmod("/poster-fixture",0o700)'])
        created.append(initializer)
        owned_container(initializer, run_id)
        run(['docker', 'start', initializer])
        if run(['docker', 'wait', initializer]) != '0':
            raise RuntimeError('Fixture volume initialization failed')
        access = 'fixture-operator'
        secret = uuid.uuid4().hex
        fixture_environment = ['--env', 'POSTER_FILE_FIXTURE=owned-linux-volume', '--env', 'POSTER_FILE_FIXTURE_ROOT=/poster-fixture',
                               '--env', 'POSTER_MINIO_FIXTURE=owned-network-none', '--env', 'POSTER_FIXTURE_RUN_ID=' + run_id,
                               '--env', 'POSTER_MINIO_FIXTURE_ACCESS=' + access, '--env', 'POSTER_MINIO_FIXTURE_SECRET=' + secret]
        minio = run(['docker', 'create', *common, '--network', 'none', '--user', '10001:10001', '--memory', '256m', '--cpus', '1', '--pids-limit', '128',
                     '--tmpfs', '/data:rw,nosuid,size=64m,uid=10001,gid=10001,mode=0700', '--tmpfs', '/tmp:rw,nosuid,size=16m,mode=1777',
                     '--env', 'MINIO_ROOT_USER=' + access, '--env', 'MINIO_ROOT_PASSWORD=' + secret,
                     '--env', 'MINIO_BROWSER=off', images['minio'], 'server', '/data', '--address', ':9000'])
        created.append(minio)
        facts = owned_container(minio, run_id)
        if facts['HostConfig']['NetworkMode'] != 'none' or facts['HostConfig']['PortBindings'] or facts['Mounts']:
            raise RuntimeError('Fixture MinIO must have no network, host ports or persistent mounts')
        run(['docker', 'start', minio])
        python_arguments = [*common, '--network', 'container:' + minio, '--user', '10001:10001', '--memory', '256m', '--cpus', '1', '--pids-limit', '64',
                            '--tmpfs', '/tmp:rw,nosuid,size=64m,mode=1777', '--workdir', '/workspace',
                            '--mount', 'type=volume,source=' + volume + ',target=/poster-fixture',
                            '--mount', 'type=bind,source=' + str(stage / 'crawler') + ',target=/workspace/crawler,readonly',
                            '--env', 'PYTHONPATH=/workspace', *fixture_environment]
        helper = run(['docker', 'create', *python_arguments, images['source'], 'python', '-m', 'crawler.poster_files_fixture'])
        created.append(helper)
        owned_container(helper, run_id)
        run(['docker', 'start', helper])
        ready = False
        for attempt in range(60):
            probe = subprocess.run(['docker', 'exec', helper, 'python', '-c',
                                    'from pathlib import Path; import urllib.request; '
                                    'assert Path("/poster-fixture/interop/ready").is_file(); '
                                    'assert urllib.request.urlopen("http://127.0.0.1:9000/minio/health/ready", timeout=1).status==200'],
                                   capture_output=True, timeout=5)
            if probe.returncode == 0:
                ready = True
                break
            if not owned_container(helper, run_id)['State']['Running']:
                break
            time.sleep(0.2)
        if not ready:
            raise RuntimeError('Fixture MinIO/Python helper did not become ready')
        python_suite = ('import json,sys,unittest; '
                        'suite=unittest.defaultTestLoader.loadTestsFromNames(["crawler.test_poster_files","crawler.test_gying_crawler"]); '
                        'result=unittest.TextTestRunner(verbosity=1).run(suite); '
                        'print(json.dumps({"fixture":"poster-python-results","tests":result.testsRun,"skipped":len(result.skipped),'
                        '"failures":len(result.failures),"errors":len(result.errors)})); '
                        'sys.exit(0 if result.wasSuccessful() and result.testsRun>=70 and not result.skipped else 1)')
        python_tests = run(['docker', 'create', *python_arguments, images['source'], 'python', '-c', python_suite])
        created.append(python_tests)
        owned_container(python_tests, run_id)
        run(['docker', 'start', python_tests])
        runner = run(['docker', 'create', *common, '--network', 'container:' + minio, '--user', '10001:10001', '--memory', '1536m', '--cpus', '2', '--pids-limit', '256',
                      '--tmpfs', '/tmp:rw,nosuid,size=512m,mode=1777', '--workdir', '/workspace',
                      '--mount', 'type=volume,source=' + volume + ',target=/poster-fixture',
                      '--mount', 'type=bind,source=' + str(stage / 'backend') + ',target=/workspace',
                      '--mount', 'type=bind,source=' + str(cache) + ',target=/m2,readonly',
                      '--mount', 'type=bind,source=' + str(settings) + ',target=/settings.xml,readonly',
                      '--env', 'HOME=/tmp', '--env', 'MAVEN_CONFIG=/tmp/maven',
                      *fixture_environment, '--env', 'POSTER_PYTHON_FIXTURE=owned-mailbox',
                      images['maven'], 'mvn', '-o', '-B', '-ntp', '-s', '/settings.xml', '-gs', '/settings.xml',
                      '-Duser.home=/tmp', '-Dtest=FilePosterStoreTest,FilePosterControllerTest,FilePosterStoreLinuxTest,PosterStorageServiceTest,PosterStorageMinioTest,PosterFileInteropTest', 'test'])
        created.append(runner)
        facts = owned_container(runner, run_id)
        if facts['HostConfig']['NetworkMode'] != 'container:' + minio or facts['HostConfig']['PortBindings']:
            raise RuntimeError('Fixture runner isolation failed')
        run(['docker', 'start', runner])
        log = subprocess.run(['docker', 'logs', '--follow', runner], capture_output=True, text=True, encoding='utf-8', timeout=600)
        (stage / 'maven.log').write_text(log.stdout + log.stderr, encoding='utf-8')
        exit_code = int(run(['docker', 'wait', runner]))
        classes = {}
        for report in (stage / 'backend/target/surefire-reports').glob('TEST-*.xml'):
            suite = ET.parse(report).getroot()
            classes[suite.attrib['name'].rsplit('.', 1)[-1]] = {key: int(suite.attrib.get(key, 0)) for key in ('tests', 'failures', 'errors', 'skipped')}
        result['tests'] = classes
        python_log = subprocess.run(['docker', 'logs', '--follow', python_tests], capture_output=True, text=True, encoding='utf-8', timeout=120)
        (stage / 'python.log').write_text(python_log.stdout + python_log.stderr, encoding='utf-8')
        python_exit = int(run(['docker', 'wait', python_tests]))
        result['pythonPassed'] = python_exit == 0
        result['pythonTests'] = next((document for line in python_log.stdout.splitlines() if line.startswith('{')
                                     and (document := json.loads(line)).get('fixture') == 'poster-python-results'), None)
        passed = exit_code == 0 and all(name in classes and classes[name]['tests'] >= minimum
                                      and all(classes[name][key] == 0 for key in ('failures','errors','skipped'))
                                      for name, minimum in [('FilePosterStoreTest',11), ('FilePosterControllerTest',10), ('FilePosterStoreLinuxTest',8),
                                                            ('PosterStorageServiceTest',6), ('PosterStorageMinioTest',3), ('PosterFileInteropTest',3)]) and python_exit == 0
    finally:
        for identifier in reversed(created):
            facts = owned_container(identifier, run_id)
            if facts['State']['Running']:
                run(['docker', 'stop', '--time', '5', identifier])
            run(['docker', 'rm', identifier])
        owned_volume(volume, run_id)
        run(['docker', 'volume', 'rm', volume])
        result['cleanup'] = True
        result['passed'] = passed
        (stage / 'result.json').write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
        print(json.dumps({'result':str(stage / 'result.json'),'passed':passed,'tests':result.get('tests'),
                          'pythonTests':result.get('pythonTests'),'cleanup':True}), flush=True)
    if not passed:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
