#!/usr/bin/env python3
"""Verify every image in a retained owned copy using the compiled Java reader, without source access."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import uuid


KIND = 'poster-copy-java-audit'


def run(arguments, timeout=120):
    result = subprocess.run(arguments, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError('Audit command failed: ' + result.stderr.decode('utf-8', errors='replace')[-1500:])
    return result.stdout.decode('utf-8').strip()


def container_owned(identifier, run_id):
    facts = json.loads(run(['docker', 'inspect', identifier]))[0]
    if facts['Id'] != identifier or facts['Config']['Labels'].get('com.gying.fixture') != KIND or facts['Config']['Labels'].get('com.gying.fixture.run') != run_id:
        raise RuntimeError('Audit container ownership mismatch')
    return facts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--copy', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--libraries', type=Path, required=True)
    arguments = parser.parse_args()
    repo = Path(run(['git', 'rev-parse', '--show-toplevel'])).resolve()
    copy = arguments.copy.resolve(strict=True)
    receipt_path = copy / 'result.json'
    receipt = json.loads(receipt_path.read_text(encoding='utf-8'))
    if receipt.get('complete') is not True or receipt.get('productionChanged') is not False or receipt.get('sourceReadOnly') is not True or not re.fullmatch('[0-9a-f]{12}', receipt.get('runId', '')):
        raise RuntimeError('A completed owned verification copy is required')
    volume = receipt['verificationVolume']
    volume_kind = receipt.get('volumeKind', 'poster-verification-copy')
    copy_run_id = receipt.get('copyRunId', receipt['runId'])
    if volume_kind not in ('poster-verification-copy', 'poster-verification-recovery') or not re.fullmatch('[0-9a-f]{12}', copy_run_id):
        raise RuntimeError('Unsupported owned verification volume role')
    facts = json.loads(run(['docker', 'volume', 'inspect', volume]))[0]
    if facts['Name'] != volume or facts['Labels'].get('com.gying.fixture') != volume_kind or facts['Labels'].get('com.gying.fixture.run') != receipt['runId']:
        raise RuntimeError('Retained verification volume ownership mismatch')
    output = arguments.output.resolve()
    if output == repo or output.is_relative_to(repo) or output.exists():
        raise ValueError('Choose a new Java audit output directory outside the workspace')
    output.mkdir(parents=True)
    java = arguments.java.resolve(strict=True)
    libraries = arguments.libraries.resolve(strict=True)
    if not list(libraries.glob('spring-jdbc-*.jar')):
        raise ValueError('Use the existing backend runtime libraries')
    source = repo / 'tools/benchmarks/PosterCopyAudit.java'
    backend_classes = repo / 'backend/target/classes'
    source_hash = hashlib.sha256(source.read_bytes()).hexdigest()
    implementation = backend_classes / 'com/gying/movie/service/impl/FilePosterStore.class'
    implementation_hash = hashlib.sha256(implementation.read_bytes()).hexdigest()
    manifest_hash = hashlib.sha256((copy / 'object-manifest.json').read_bytes()).hexdigest()
    if receipt.get('objectManifestSha256', manifest_hash) != manifest_hash:
        raise RuntimeError('Original image manifest differs from the recorded recovery digest')
    classpath = os.pathsep.join([str(backend_classes), str(libraries / '*')])
    javac = java.with_name('javac.exe' if os.name == 'nt' else 'javac')
    run([str(javac), '-encoding', 'UTF-8', '-cp', classpath, '-d', str(output / 'classes'), str(source)])
    image = run(['docker', 'image', 'inspect', 'maven:3.9-eclipse-temurin-17', '--format', '{{.Id}}'])
    run_id = uuid.uuid4().hex[:12]
    identifier = None
    result = {'copyRunId': copy_run_id, 'volumeRunId': receipt['runId'], 'sourceAccess': False, 'productionChanged': False, 'cutoverApproved': False,
              'image': image, 'auditSourceSha256': source_hash, 'filePosterClassSha256': implementation_hash,
              'objectManifestSha256': manifest_hash, 'volumeRetained': volume}
    try:
        identifier = run(['docker', 'create', '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id,
                          '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
                          '--user', '10001:10001', '--memory', '256m', '--cpus', '1', '--pids-limit', '64',
                          '--tmpfs', '/tmp:rw,nosuid,size=32m,mode=1777',
                          '--mount', 'type=volume,source=' + volume + ',target=/poster-copy',
                          '--mount', 'type=bind,source=' + str(copy / 'object-manifest.json') + ',target=/manifest.json,readonly',
                          '--mount', 'type=bind,source=' + str(output) + ',target=/audit',
                          '--mount', 'type=bind,source=' + str(backend_classes) + ',target=/backend-classes,readonly',
                          '--mount', 'type=bind,source=' + str(libraries) + ',target=/libraries,readonly',
                          image, 'java', '-Xms32m', '-Xmx128m', '-XX:ActiveProcessorCount=1', '-Dfile.encoding=UTF-8',
                          '-cp', '/audit/classes:/backend-classes:/libraries/*', 'com.gying.movie.service.impl.PosterCopyAudit',
                          copy_run_id, '/manifest.json', '/audit/java-result.json'])
        audited = container_owned(identifier, run_id)
        if audited['HostConfig']['NetworkMode'] != 'none' or audited['HostConfig']['PortBindings']:
            raise RuntimeError('Audit container must have no network or ports')
        run(['docker', 'start', identifier])
        log = subprocess.run(['docker', 'logs', '--follow', identifier], capture_output=True, text=True, encoding='utf-8', timeout=600)
        (output / 'java.log').write_text(log.stdout + log.stderr, encoding='utf-8')
        exit_code = int(run(['docker', 'wait', identifier]))
        if exit_code:
            raise RuntimeError('Java image verification failed; see audit log')
        observed = json.loads((output / 'java-result.json').read_text(encoding='utf-8'))
        if observed['verifiedObjects'] != receipt['copiedObjects'] or observed['verifiedBytes'] != receipt['copiedBytes'] or observed['pendingMarkers']:
            raise RuntimeError('Java verification totals do not match the original copy')
        if hashlib.sha256(implementation.read_bytes()).hexdigest() != implementation_hash or hashlib.sha256((copy / 'object-manifest.json').read_bytes()).hexdigest() != manifest_hash:
            raise RuntimeError('Compiled implementation or manifest changed during audit')
        result.update({'passed': True, 'javaResult': observed})
    finally:
        if identifier is not None:
            facts = container_owned(identifier, run_id)
            if facts['State']['Running']:
                run(['docker', 'stop', '--time', '5', identifier])
            run(['docker', 'rm', identifier])
        result['auditContainerRemoved'] = identifier is not None
        (output / 'result.json').write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
        print(json.dumps(result), flush=True)


if __name__ == '__main__':
    main()
