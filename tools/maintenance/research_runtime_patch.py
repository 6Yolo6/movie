"""Build a reviewed application JAR overlay without changing unrelated entries."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import zipfile

from research_work_profile import CLASS_PREFIXES, candidate_manifest


def scope_rules(scope):
    if scope == 'research':
        return CLASS_PREFIXES, candidate_manifest
    if scope == 'recommendation':
        from recommendation_work_profile import CLASS_PREFIX, candidate_manifest as recommendation_manifest
        return (CLASS_PREFIX,), recommendation_manifest
    if scope == 'home':
        from home_sql_work_profile import CLASS as mapper_class, candidate_manifest as home_manifest
        return (mapper_class[:-6],), home_manifest
    raise ValueError('Unknown bounded application overlay scope')


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def crypto_signature(entry):
    return entry.filename.upper().startswith('META-INF/') and (
        entry.filename.upper().endswith(('.RSA', '.DSA', '.EC'))
        or entry.filename.upper().endswith('.SF')
        and not (entry.filename == 'META-INF/BOOT.SF' and entry.file_size == 0))


def reviewed_class(name, scope='research'):
    prefixes, _ = scope_rules(scope)
    if scope == 'home':
        return name == prefixes[0] + '.class'
    prefix = 'com/gying/movie/service/impl/'
    if not name.startswith(prefix) or '/' in name[len(prefix):]:
        return False
    filename = name[len(prefix):]
    return filename.endswith('.class') and any(filename == outer + '.class' or filename.startswith(outer + '$') for outer in prefixes)


def verify_overlay(source, candidate, scope='research'):
    scope_rules(scope)
    with zipfile.ZipFile(source) as before, zipfile.ZipFile(candidate) as after:
        for archive in (before, after):
            entries = archive.infolist()
            if len(entries) > 5000 or len({entry.filename for entry in entries}) != len(entries) or sum(entry.file_size for entry in entries) > 128 * 1024 ** 2:
                raise ValueError('Unbounded or duplicate JAR entries')
            if any(crypto_signature(entry) for entry in entries):
                raise ValueError('Signed JARs cannot be overlaid')
        if not set(before.namelist()).issubset(after.namelist()):
            raise ValueError('Runtime entries were removed')
        changes = []
        classes = {}
        for name in after.namelist():
            content = after.read(name)
            original = before.read(name) if name in before.namelist() else None
            if reviewed_class(name, scope):
                classes[name] = hashlib.sha256(content).hexdigest()
            if content == original:
                continue
            if not reviewed_class(name, scope) or len(content) < 8 or content[:4] != b'\xca\xfe\xba\xbe' or struct.unpack('>HH', content[4:8]) != (0, 61):
                raise ValueError('Only reviewed Java 17 application classes may change')
            if original is not None:
                for attribute in (b'LineNumberTable', b'LocalVariableTable', b'MethodParameters'):
                    if attribute in original and attribute not in content:
                        raise ValueError('Compilation metadata changed')
            changes.append(name)
        if not changes or len(classes) > 12:
            raise ValueError('A bounded nonempty Research overlay is required')
    return {'sourceJarSha256': sha256(source), 'candidateJarSha256': sha256(candidate),
            'candidateClasses': classes, 'changedEntries': sorted(changes),
            'unrelatedEntriesPreserved': True, 'compilationMetadataPreserved': True, 'productionReady': False}


def patch(source, classes, destination, scope='research'):
    source_sha = sha256(source)
    _, manifest_function = scope_rules(scope)
    manifest = manifest_function(classes)
    replacements = {}
    for name, expected in manifest.items():
        data = (classes / name).read_bytes()
        if len(data) > 2 * 1024 ** 2 or len(data) < 8 or data[:4] != b'\xca\xfe\xba\xbe' or struct.unpack('>HH', data[4:8]) != (0, 61):
            raise ValueError('Only bounded Java 17 class files are permitted')
        if hashlib.sha256(data).hexdigest() != expected:
            raise ValueError('Candidate changed while preparing the JAR')
        replacements[name] = data
    if destination.exists() or destination.resolve() == source.resolve():
        raise ValueError('Use a new destination, never overwrite the source JAR')
    with zipfile.ZipFile(source) as original:
        entries = original.infolist()
        if len(entries) > 5000 or len({entry.filename for entry in entries}) != len(entries) or sum(entry.file_size for entry in entries) > 128 * 1024 ** 2:
            raise ValueError('Unbounded or duplicate JAR entries')
        if any(crypto_signature(entry) for entry in entries):
            raise ValueError('Signed JARs cannot be overlaid')
        if 'META-INF/MANIFEST.MF' not in original.namelist():
            raise ValueError('The runtime JAR manifest is required')
        original_hashes = {}
        with zipfile.ZipFile(destination, 'x', compression=zipfile.ZIP_DEFLATED) as candidate:
            for entry in entries:
                content = original.read(entry)
                original_hashes[entry.filename] = hashlib.sha256(content).hexdigest()
                if entry.filename in replacements:
                    for attribute in (b'LineNumberTable', b'LocalVariableTable', b'MethodParameters'):
                        if attribute in content and attribute not in replacements[entry.filename]:
                            raise ValueError('Existing debugging or parameter metadata was lost')
                candidate.writestr(entry, replacements.get(entry.filename, content))
            for name, content in replacements.items():
                if name not in original_hashes:
                    candidate.writestr(name, content)
    with zipfile.ZipFile(destination) as candidate:
        if set(candidate.namelist()) != set(original_hashes) | set(replacements):
            raise ValueError('Unexpected overlay entries')
        changed = []
        for name in candidate.namelist():
            actual = hashlib.sha256(candidate.read(name)).hexdigest()
            if name in replacements:
                if actual != manifest[name]:
                    raise ValueError('Candidate class verification failed')
                if actual != original_hashes.get(name):
                    changed.append(name)
            elif actual != original_hashes[name]:
                raise ValueError('An unrelated runtime entry changed')
    if sha256(source) != source_sha:
        raise ValueError('The source JAR changed during overlay construction')
    return {'sourceJarSha256': source_sha, 'candidateJarSha256': sha256(destination),
            'candidateClasses': manifest, 'changedEntries': sorted(changed),
            'unrelatedEntriesPreserved': True, 'compilationMetadataPreserved': True, 'productionReady': False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', type=Path, required=True)
    parser.add_argument('--classes', type=Path, required=True)
    parser.add_argument('--expected-sha256', required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--scope', choices=('research', 'recommendation', 'home'), default='research')
    args = parser.parse_args()
    source = args.jar.resolve(strict=True)
    classes = args.classes.resolve(strict=True)
    output = args.output.resolve()
    if sha256(source) != args.expected_sha256 or source.stat().st_size > 128 * 1024 ** 2:
        raise ValueError('The reviewed runtime JAR fingerprint differs')
    if output.exists():
        raise ValueError('Use a new evidence directory')
    output.mkdir(parents=True)
    report = patch(source, classes, output / source.name, args.scope)
    (output / 'manifest.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(json.dumps({'changedEntries': report['changedEntries'], 'unrelatedEntriesPreserved': True, 'productionReady': False}))


if __name__ == '__main__':
    main()
