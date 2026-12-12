"""Run compact Research SQL contracts on a disposable network-none MySQL; plan by default."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import posixpath
import re
import shutil
import subprocess
import time
import uuid

from catalog_loaded_profile import PACKAGE, check_loaded, class_manifest, execute, library_manifest
from catalog_compact_artifact import load_screen


KIND = 'catalog-research-sql-contract'
JAR = 'movie-backend-0.0.1-SNAPSHOT.jar'


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def bind_source(value):
    selected = str(value).replace('\\', '/')
    translated = re.fullmatch(r'/run/desktop/mnt/host/([a-zA-Z])/(.+)', selected)
    if translated:
        selected = translated[1] + ':/' + translated[2]
    selected = posixpath.normpath(selected)
    return selected.casefold() if re.match(r'^[a-zA-Z]:/', selected) else selected


def own(identifier, run_id, output, mysql=None, arm=None):
    if not re.fullmatch('[0-9a-f]{64}', identifier) or not re.fullmatch('[0-9a-f]{12}', run_id):
        raise RuntimeError('Use full fixture IDs and the generated run label')
    if (mysql is None and arm is not None or mysql is not None
            and (arm not in ('baseline', 'candidate') or mysql == identifier or not re.fullmatch('[0-9a-f]{64}', mysql))):
        raise RuntimeError('SQL fixture role or parent differs')
    template = '{"id":{{json .Id}},"labels":{{json .Config.Labels}},"network":{{json .HostConfig.NetworkMode}},"ports":{{json .HostConfig.PortBindings}},"privileged":{{json .HostConfig.Privileged}},"readonly":{{json .HostConfig.ReadonlyRootfs}},"mounts":{{json .Mounts}},"running":{{json .State.Running}},"exit":{{json .State.ExitCode}},"oom":{{json .State.OOMKilled}}}'
    facts = json.loads(execute(['docker', 'inspect', '--format', template, identifier]))
    labels = facts.get('labels') or {}
    if (facts['id'] != identifier or facts['ports'] or facts['privileged'] or facts['readonly'] is not True
            or labels.get('com.gying.fixture') != KIND or labels.get('com.gying.fixture.run') != run_id):
        raise RuntimeError('SQL fixture ownership differs; refusing mutation/cleanup')
    expected_mounts = {}
    if mysql is None:
        if facts['network'] != 'none':
            raise RuntimeError('MySQL must have no network')
    else:
        if facts['network'] != 'container:' + mysql:
            raise RuntimeError('SQL runner may share only the marked MySQL loopback')
        own(mysql, run_id, output)
        expected_mounts = {'/probe': (output / 'probe', False), '/context.json': (output / 'context.json', False),
                           '/results': (run_directory(output, arm), True)}
        if arm == 'candidate':
            expected_mounts['/candidate'] = (output / 'candidate', False)
    mounts = facts.get('mounts') or []
    if len(mounts) != len(expected_mounts) or len({mount.get('Destination') for mount in mounts}) != len(mounts):
        raise RuntimeError('SQL fixture mount set differs')
    for mount in mounts:
        expected = expected_mounts.get(mount.get('Destination'))
        if (expected is None or mount.get('Type') != 'bind' or bind_source(mount.get('Source', '')) != bind_source(expected[0])
                or mount.get('RW') is not expected[1]):
            raise RuntimeError('SQL fixture mount source or writable scope differs')
    return facts


def run_directory(output, arm):
    if arm not in ('baseline', 'candidate'):
        raise ValueError('Unknown SQL contract arm')
    return output / ('run-' + arm)


def check_output(output, repo, inputs):
    output = output.resolve()
    if (output.exists() or output.is_relative_to(repo.resolve())
            or any(output.is_relative_to(path.resolve()) or path.resolve().is_relative_to(output) for path in inputs)):
        raise ValueError('Use a new external evidence directory separate from all inputs')
    return output


def check_contract(result, expected, candidate):
    check_loaded(result, 'CatalogResearchService', expected, candidate)
    if (result.get('sqlContractsPassed') is not True or type(result.get('checks')) is not int or result['checks'] < 30
            or not isinstance(result.get('digest'), str) or not re.fullmatch('[0-9a-f]{64}', result['digest'])
            or not isinstance(result.get('mysqlVersion'), str) or not result['mysqlVersion'].strip()):
        raise ValueError('The complete SQL contract result and digest are required')


def cleanup_created(created, run_id, output, mysql, report):
    for identifier, arm in reversed(created):
        try:
            facts = own(identifier, run_id, output, mysql if arm else None, arm)
            if facts['running']:
                execute(['docker', 'stop', '--time', '10', identifier], timeout=30)
            execute(['docker', 'rm', identifier])
            if execute(['docker', 'ps', '-aq', '--no-trunc', '--filter', 'id=' + identifier]).strip():
                raise RuntimeError('SQL fixture remains after cleanup')
            report['cleanup'].append({'id': identifier, 'removed': True})
        except Exception as error:
            report['complete'] = False
            report['cleanup'].append({'id': identifier, 'removed': False, 'error': type(error).__name__})


def finish_report(output, report):
    if len(report['cleanup']) != 3 or not all(item.get('removed') is True for item in report['cleanup']):
        report['complete'] = False
    (output / 'summary.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    return 0 if report['complete'] else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--runtime', type=Path, required=True)
    parser.add_argument('--libraries', type=Path, help='Existing dependency directory; defaults to <runtime>/lib')
    parser.add_argument('--classes', type=Path, required=True)
    parser.add_argument('--screen-root', type=Path, required=True)
    parser.add_argument('--gate', type=Path, required=True)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--run', action='store_true')
    args = parser.parse_args()
    repo = Path(execute(['git', 'rev-parse', '--show-toplevel']).decode().strip()).resolve()
    screen = load_screen(args.screen_root, args.gate)
    runtime, classes, java = (path.resolve(strict=True) for path in (args.runtime, args.classes, args.java))
    manifest = class_manifest(classes, 'CatalogResearchService')
    if digest(runtime / JAR) != screen['runtimeJarSha256'] or manifest != screen['candidateClasses']:
        raise ValueError('SQL runner must use the screened frozen JAR/classes')
    protocol = json.loads((args.screen_root / 'protocol.json').read_text(encoding='utf-8'))
    image = protocol['production']['image']
    if not re.fullmatch('sha256:[0-9a-f]{64}', image):
        raise ValueError('Use the frozen immutable image')
    execute(['docker', 'image', 'inspect', image, '--format', '{{.Id}}'])
    mysql_image = execute(['docker', 'image', 'inspect', 'mysql:8.0', '--format', '{{.Id}}']).decode().strip()
    library_directory, libraries = library_manifest(runtime, protocol['libraries'], args.libraries)
    print(json.dumps({'mode': 'run' if args.run else 'plan', 'image': image, 'mysqlImage': mysql_image,
                      'network': 'none; Java shares only fixture loopback', 'hostPorts': [],
                      'sourceJarSha256': screen['runtimeJarSha256'], 'candidateClassCount': len(manifest),
                      'productionReady': False}, indent=2), flush=True)
    if not args.run:
        return 0
    output = check_output(args.output, repo, (runtime, classes, args.screen_root, args.gate, java))
    output.mkdir(parents=True)
    probe, candidate = output / 'probe', output / 'candidate'
    sources = [repo / 'tools/benchmarks/CatalogLoadedProfile.java', repo / 'tools/benchmarks/CatalogResearchSqlProfile.java']
    for source in sources:
        shutil.copyfile(source, output / source.name)
    fingerprints = {path.name: digest(path) for path in [*sources, Path(__file__)]}
    shutil.copyfile(Path(__file__), output / Path(__file__).name)
    for name, expected in manifest.items():
        destination = candidate / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(classes / name, destination)
        if digest(destination) != expected:
            raise ValueError('SQL candidate changed while freezing')
    execute([str(java.with_name('javac.exe' if os.name == 'nt' else 'javac')), '--release', '17', '-encoding', 'UTF-8', '-g', '-parameters',
             '-cp', os.pathsep.join((str(runtime / JAR), str(library_directory / '*'))), '-d', str(probe),
             *(str(output / path.name) for path in sources)])
    run_id = uuid.uuid4().hex[:12]
    (output / 'context.json').write_text(json.dumps({'runId': run_id}) + '\n', encoding='utf-8')
    common = ['--pull', 'never', '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
              '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id]
    report = {'sourceJarSha256': screen['runtimeJarSha256'], 'candidateClasses': manifest,
              'image': image, 'mysqlImage': mysql_image, 'librarySource': str(library_directory),
              'sources': fingerprints, 'runs': [], 'cleanup': [],
              'productionReady': False, 'complete': False, 'scope': 'Frozen-artifact SQL contracts; not current production performance'}
    created = []
    try:
        mysql = execute(['docker', 'create', *common, '--network', 'none', '--hostname', 'research-sql-' + run_id,
                         '--user', '999:999', '--memory', '768m', '--memory-swap', '768m', '--cpus', '1', '--pids-limit', '256',
                         '--tmpfs', '/var/lib/mysql:rw,nosuid,size=512m,uid=999,gid=999',
                         '--tmpfs', '/var/run/mysqld:rw,nosuid,size=16m,uid=999,gid=999', '--tmpfs', '/tmp:rw,nosuid,size=64m,mode=1777',
                         '--env', 'MYSQL_ALLOW_EMPTY_PASSWORD=yes', '--env', 'MYSQL_DATABASE=research_fixture_' + run_id,
                         '--env', 'MYSQL_INITDB_SKIP_TZINFO=1', '--env', 'TZ=Asia/Shanghai', mysql_image,
                         '--mysqlx=OFF', '--skip-log-bin', '--innodb-buffer-pool-size=64M']).decode().strip()
        created.append((mysql, None))
        own(mysql, run_id, output)
        execute(['docker', 'start', mysql])
        for _ in range(100):
            ping = subprocess.run(['docker', 'exec', mysql, 'mysqladmin', '-h127.0.0.1', '-uroot', 'ping'], capture_output=True, timeout=10)
            if ping.returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError('SQL fixture MySQL did not become ready')
        sql = "CREATE TABLE fixture_marker(run_id CHAR(12) PRIMARY KEY); INSERT INTO fixture_marker VALUES ('" + run_id + "');"
        process = subprocess.run(['docker', 'exec', '-i', mysql, 'mysql', '-h127.0.0.1', '-uroot', 'research_fixture_' + run_id],
                                 input=sql.encode(), capture_output=True, timeout=30)
        if process.returncode:
            raise RuntimeError('SQL marker initialization failed')
        for arm in ('baseline', 'candidate'):
            destination = run_directory(output, arm)
            destination.mkdir()
            expected = manifest[(PACKAGE / 'CatalogResearchService.class').as_posix()] if arm == 'candidate' else protocol['baselineClassSha256']
            mounts = ['--mount', 'type=bind,source=' + str(probe) + ',target=/probe,readonly',
                      '--mount', 'type=bind,source=' + str(output / 'context.json') + ',target=/context.json,readonly',
                      '--mount', 'type=bind,source=' + str(destination) + ',target=/results']
            if arm == 'candidate':
                mounts += ['--mount', 'type=bind,source=' + str(candidate) + ',target=/candidate,readonly']
            identifier = execute(['docker', 'create', *common, '--network', 'container:' + mysql, '--user', '10001:10001',
                    '--memory', '1g', '--memory-swap', '1g', '--cpus', '2', '--pids-limit', '128',
                    '--tmpfs', '/tmp:rw,nosuid,size=64m,mode=1777', *mounts, '--entrypoint', 'java', image,
                    '-Xms128m', '-Xmx512m', '-XX:+UseG1GC', '-XX:ActiveProcessorCount=2', '-Dfile.encoding=UTF-8',
                    '-Duser.timezone=Asia/Shanghai', '-cp', '/probe:' + ('/candidate:' if arm == 'candidate' else '') + '/app/' + JAR + ':/app/lib/*',
                    'com.gying.movie.service.impl.CatalogLoadedProfile', 'com.gying.movie.service.impl.CatalogResearchService',
                    expected, 'file:/candidate/' if arm == 'candidate' else 'file:/app/' + JAR, 'sql-contract', '/context.json', '/results/result.json']).decode().strip()
            created.append((identifier, arm))
            own(identifier, run_id, output, mysql, arm)
            logs = subprocess.run(['docker', 'start', '--attach', identifier], capture_output=True, timeout=180)
            (destination / 'java.log').write_bytes(logs.stdout + logs.stderr)
            facts = own(identifier, run_id, output, mysql, arm)
            if facts['running'] or facts['exit'] != 0 or facts['oom']:
                raise RuntimeError('SQL probe failed; inspect its isolated java.log')
            result = json.loads((destination / 'result.json').read_text(encoding='utf-8'))
            check_contract(result, expected, arm == 'candidate')
            report['runs'].append(dict(result, arm=arm))
            print(json.dumps({'arm': arm, 'checks': result['checks'], 'digest': result['digest']}), flush=True)
        report['digestEqual'] = report['runs'][0]['digest'] == report['runs'][1]['digest']
        if not report['digestEqual']:
            raise RuntimeError('SQL contract outputs differ')
        if report['runs'][0]['mysqlVersion'] != report['runs'][1]['mysqlVersion']:
            raise RuntimeError('The paired SQL versions differ')
        if (any(digest(path) != fingerprints[path.name] for path in [*sources, Path(__file__)])
                or digest(runtime / JAR) != screen['runtimeJarSha256'] or class_manifest(classes, 'CatalogResearchService') != manifest
                or library_manifest(runtime, libraries, library_directory) != (library_directory, libraries)
                or load_screen(args.screen_root, args.gate) != screen
                or json.loads((args.screen_root / 'protocol.json').read_text(encoding='utf-8')) != protocol):
            raise RuntimeError('SQL input/source artifacts changed')
        report['complete'] = True
    finally:
        cleanup_created(created, run_id, output, created[0][0] if created else None, report)
        status = finish_report(output, report)
    print(json.dumps({'summary': str(output / 'summary.json'), 'complete': report['complete'], 'digestEqual': report.get('digestEqual')}))
    return status


if __name__ == '__main__':
    raise SystemExit(main())
