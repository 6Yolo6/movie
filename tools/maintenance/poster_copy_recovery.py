#!/usr/bin/env python3
"""Encrypt and restore an owned original-image verification copy; never writes production data."""
import argparse
import datetime as dt
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import uuid


KIND = 'poster-verification-recovery'


def command(arguments, timeout=120):
    result = subprocess.run(arguments, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError('Recovery command failed: ' + arguments[0])
    return result.stdout.decode('utf-8').strip()


def owned_container(identifier, run_id):
    facts = json.loads(command(['docker', 'inspect', identifier]))[0]
    if facts['Id'] != identifier or facts['Config']['Labels'].get('com.gying.fixture') != KIND or facts['Config']['Labels'].get('com.gying.fixture.run') != run_id:
        raise RuntimeError('Recovery container ownership mismatch')
    return facts


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def validate_source(source):
    if source.get('complete') is not True or source.get('productionChanged') is not False or source.get('sourceReadOnly') is not True or not re.fullmatch('[0-9a-f]{12}', source.get('runId', '')):
        raise RuntimeError('Completed owned verification copy is required')
    if type(source.get('copiedBytes')) is not int or type(source.get('copiedObjects')) is not int or not 0 < source['copiedBytes'] <= 2 * 1024 ** 3 or not 0 < source['copiedObjects'] <= 30000:
        raise RuntimeError('Verification copy exceeds the bounded recovery scope')
    if source.get('volumeKind', 'poster-verification-copy') != 'poster-verification-copy':
        raise RuntimeError('Recovery must start from the original verification copy')


def validate_manifest(data, source):
    rows = json.loads(data)
    if len(rows) != source['copiedObjects'] or sum(row['bytes'] for row in rows) != source['copiedBytes'] or len({row['key'] for row in rows}) != len(rows):
        raise RuntimeError('Original image manifest does not match verification totals')
    for row in rows:
        if type(row['bytes']) is not int or row['bytes'] <= 0 or not re.fullmatch('[0-9a-f]{64}', row.get('sha256', '')):
            raise RuntimeError('Original image manifest contains invalid verification data')
    digest = hashlib.sha256(data).hexdigest()
    if source.get('objectManifestSha256', digest) != digest:
        raise RuntimeError('Original image manifest digest differs from the recorded copy')
    return digest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--copy', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--key-config', type=Path, required=True, help='Existing restricted maintenance configuration; only age/recipient/identity paths are read')
    parser.add_argument('--execute', action='store_true')
    arguments = parser.parse_args()
    repo = Path(command(['git', 'rev-parse', '--show-toplevel'])).resolve()
    copy = arguments.copy.resolve(strict=True)
    source = json.loads((copy / 'result.json').read_text(encoding='utf-8'))
    validate_source(source)
    manifest = copy / 'object-manifest.json'
    manifest_hash = validate_manifest(manifest.read_bytes(), source)
    source_volume = source['verificationVolume']
    volume = json.loads(command(['docker', 'volume', 'inspect', source_volume]))[0]
    if volume['Labels'].get('com.gying.fixture') != 'poster-verification-copy' or volume['Labels'].get('com.gying.fixture.run') != source['runId']:
        raise RuntimeError('Source verification volume ownership mismatch')
    output = arguments.output.resolve()
    if output == repo or output.is_relative_to(repo) or output.exists():
        raise ValueError('Use a new directory outside the workspace for the encrypted recovery material')
    ancestor = output.parent
    while not ancestor.exists():
        ancestor = ancestor.parent
    if shutil.disk_usage(ancestor).free < 4 * 1024 ** 3:
        raise RuntimeError('Existing output filesystem cannot fit encrypted archive and recovery reserve')
    config = json.loads(arguments.key_config.resolve(strict=True).read_text(encoding='utf-8-sig'))
    age = Path(config['age']).resolve(strict=True)
    identity = Path(config['ageIdentity']).resolve(strict=True)
    backup_config = json.loads(Path(config['backupConfig']).read_text(encoding='utf-8-sig'))
    recipient_file = Path(backup_config['age_recipient_file']).resolve(strict=True)
    recipient = recipient_file.read_text().strip()
    if not re.fullmatch('age1[0-9a-z]+', recipient):
        raise RuntimeError('Existing public age recipient is invalid')
    if identity.is_relative_to(repo):
        raise RuntimeError('Recovery identity must remain outside the repository')
    image = command(['docker', 'image', 'inspect', 'python:3.12-slim', '--format', '{{.Id}}'])
    report = {'mode': 'execute' if arguments.execute else 'plan-only', 'productionChanged': False, 'sourceReadOnly': True,
              'sourceCopyRunId': source['runId'], 'sourceObjects': source['copiedObjects'], 'sourceBytes': source['copiedBytes'],
              'objectManifestSha256': manifest_hash,
              'encryptedArchive': True, 'plaintextHostArchive': False, 'maxAdditionalArchiveAndRestoreBudgetBytes': 4 * 1024 ** 3,
              'limitations': ['Verification-copy recovery only; not a current cross-service production backup',
                              'No MySQL, account, source MinIO configuration, task state or live write cutover is part of this operation',
                              'Encrypted archive and fresh recovery volume are retained; no source or previous backup is pruned']}
    print(json.dumps(report), flush=True)
    if not arguments.execute:
        return
    output.mkdir(parents=True)
    run_id = uuid.uuid4().hex[:12]
    report['runId'] = run_id
    report['startedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
    containers = []
    children = []
    recovery_volume = None
    try:
        common = ['--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id,
                  '--pull', 'never', '--network', 'none', '--read-only', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
                  '--cpus', '1', '--memory', '128m', '--pids-limit', '64']
        producer = command(['docker', 'create', *common, '--user', '10001:10001',
                            '--mount', 'type=volume,source=' + source_volume + ',target=/source,readonly',
                            image, 'tar', '-cf', '-', '-C', '/source', '.'])
        containers.append(producer)
        facts = owned_container(producer, run_id)
        if any(mount.get('RW') for mount in facts['Mounts']):
            raise RuntimeError('Archive producer must have only read-only source mounts')
        backup_spec = importlib.util.spec_from_file_location('existing_encrypted_backup', repo / 'tools/security/backup.py')
        backup_module = importlib.util.module_from_spec(backup_spec)
        backup_spec.loader.exec_module(backup_module)
        archive = output / 'poster-files.tar.age'
        artifact = backup_module.encrypted_command(['docker', 'start', '-a', producer], archive, recipient, str(age))
        if command(['docker', 'wait', producer]) != '0':
            raise RuntimeError('Source archive producer failed')
        if artifact['size'] > 2 * 1024 ** 3:
            raise RuntimeError('Encrypted verification archive exceeded 2 GiB budget')
        report['archive'] = artifact
        verified = subprocess.run([str(age), '-d', '-i', str(identity), str(archive)], stdout=subprocess.DEVNULL,
                                  stderr=subprocess.DEVNULL, timeout=600)
        if verified.returncode:
            raise RuntimeError('Encrypted image archive authenticated decryption failed')
        report['authenticatedDecryptionPassed'] = True
        print(json.dumps({'encryptedArchiveBytes': artifact['size'], 'authenticatedDecryptionPassed': True}), flush=True)
        recovery_volume = KIND + '-' + run_id
        if subprocess.run(['docker', 'volume', 'inspect', recovery_volume], capture_output=True).returncode == 0:
            raise RuntimeError('Recovery volume must be newly created')
        command(['docker', 'volume', 'create', '--label', 'com.gying.fixture=' + KIND, '--label', 'com.gying.fixture.run=' + run_id, recovery_volume])
        volume = json.loads(command(['docker', 'volume', 'inspect', recovery_volume]))[0]
        if volume['Name'] != recovery_volume or volume['Labels'].get('com.gying.fixture.run') != run_id:
            raise RuntimeError('Fresh recovery volume ownership mismatch')
        initialize = command(['docker', 'create', *common, '--user', '0:0', '--cap-add', 'CHOWN', '--cap-add', 'FOWNER',
                              '--mount', 'type=volume,source=' + recovery_volume + ',target=/recovery', image,
                              'python', '-c', 'import os; os.chown("/recovery",10001,10001); os.chmod("/recovery",0o700)'])
        containers.append(initialize)
        owned_container(initialize, run_id)
        command(['docker', 'start', initialize])
        if command(['docker', 'wait', initialize]) != '0':
            raise RuntimeError('Recovery volume initialization failed')
        extractor = command(['docker', 'create', '-i', *common, '--user', '10001:10001',
                             '--mount', 'type=volume,source=' + recovery_volume + ',target=/recovery', image,
                             'tar', '-xf', '-', '--no-same-owner', '--no-same-permissions', '-C', '/recovery'])
        containers.append(extractor)
        owned_container(extractor, run_id)
        with tempfile.TemporaryFile() as errors:
            decrypt = subprocess.Popen([str(age), '-d', '-i', str(identity), str(archive)], stdout=subprocess.PIPE, stderr=errors)
            children.append(decrypt)
            restore = subprocess.Popen(['docker', 'start', '-ai', extractor], stdin=decrypt.stdout, stdout=subprocess.DEVNULL, stderr=errors)
            children.append(restore)
            decrypt.stdout.close()
            if restore.wait(timeout=600) or decrypt.wait(timeout=60):
                raise RuntimeError('Authenticated image recovery did not finish successfully')
        if command(['docker', 'wait', extractor]) != '0':
            raise RuntimeError('Recovery extractor failed')
        if hashlib.sha256(manifest.read_bytes()).hexdigest() != manifest_hash:
            raise RuntimeError('Original image manifest changed during encrypted recovery')
        shutil.copyfile(manifest, output / manifest.name)
        if hashlib.sha256((output / manifest.name).read_bytes()).hexdigest() != manifest_hash:
            raise RuntimeError('Original image manifest changed while preparing recovery audit')
        report.update({'complete': True, 'copyRunId': source['runId'], 'volumeKind': KIND, 'verificationVolume': recovery_volume,
                       'copiedObjects': source['copiedObjects'], 'copiedBytes': source['copiedBytes'], 'restoreExtractionPassed': True,
                       'javaFullAuditPending': True, 'cutoverApproved': False})
    finally:
        for child in children:
            if child.poll() is None:
                child.kill()
                child.wait()
        for identifier in reversed(containers):
            facts = owned_container(identifier, run_id)
            if facts['State']['Running']:
                command(['docker', 'stop', '--time', '5', identifier])
            command(['docker', 'rm', identifier])
        report['finishedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        report['helperContainersRemoved'] = True
        save(output / 'result.json', report)
        print(json.dumps({'output': str(output / 'result.json'), 'restoreExtractionPassed': report.get('restoreExtractionPassed', False),
                          'recoveryVolumeRetained': recovery_volume, 'productionChanged': False}), flush=True)


if __name__ == '__main__':
    main()
