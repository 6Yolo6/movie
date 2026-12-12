"""Prepare a tokenizer-only JAR bound to the verified offline screen; never deploy."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import zipfile

from catalog_loaded_profile import check_loaded, check_result, class_manifest


FAMILY = 'CatalogTextIndex'
PREFIX = 'com/gying/movie/service/impl/' + FAMILY
MAIN = PREFIX + '.class'
MAX_BYTES = 128 * 1024 ** 2


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read_json(path):
    if not path.is_file() or not 1 <= path.stat().st_size <= 4 * 1024 ** 2:
        raise ValueError('Use bounded complete evidence files')
    return json.loads(path.read_text(encoding='utf-8'))


def reviewed_class(name):
    return name.endswith('.class') and (name == MAIN or name.startswith(PREFIX + '$') and '/' not in name[len(PREFIX):])


def archive_entries(archive):
    entries = archive.infolist()
    names = {entry.filename for entry in entries}
    if (not 1 <= len(entries) <= 5000 or len(names) != len(entries)
            or sum(entry.file_size for entry in entries) > MAX_BYTES or 'META-INF/MANIFEST.MF' not in names):
        raise ValueError('Use a bounded runtime JAR with unique entries')
    for entry in entries:
        name = entry.filename.upper()
        if name.startswith('META-INF/') and (name.endswith(('.RSA', '.DSA', '.EC'))
                or name.endswith('.SF') and not (entry.filename == 'META-INF/BOOT.SF' and entry.file_size == 0)):
            raise ValueError('Do not overlay signed JARs')
    return entries


def verify_overlay(source, candidate, screen_classes=None):
    for path in (source, candidate):
        if not path.is_file() or not 1 <= path.stat().st_size <= MAX_BYTES:
            raise ValueError('Use bounded source and candidate JARs')
    with zipfile.ZipFile(source) as before, zipfile.ZipFile(candidate) as after:
        archive_entries(before)
        archive_entries(after)
        if set(before.namelist()) != set(after.namelist()):
            raise ValueError('Tokenizer overlay cannot add or remove JAR entries')
        changes, classes = [], {}
        for name in before.namelist():
            original, content = before.read(name), after.read(name)
            if reviewed_class(name):
                classes[name] = hashlib.sha256(content).hexdigest()
            if original == content:
                continue
            if (not reviewed_class(name) or not 8 <= len(content) <= 2 * 1024 ** 2
                    or content[:4] != b'\xca\xfe\xba\xbe' or struct.unpack('>HH', content[4:8]) != (0, 61)):
                raise ValueError('Only existing Java 17 tokenizer classes may change')
            for attribute in (b'LineNumberTable', b'LocalVariableTable', b'MethodParameters'):
                if attribute in original and attribute not in content:
                    raise ValueError('Tokenizer compilation metadata was lost')
            changes.append(name)
        if changes != [MAIN] or not 1 <= len(classes) <= 4:
            raise ValueError('This candidate may change only the tokenizer outer class')
        extras = {}
        if screen_classes is not None:
            if MAIN not in screen_classes or any(classes.get(name) != value for name, value in screen_classes.items()):
                raise ValueError('Patched tokenizer classes differ from the screen')
            extras = {name: value for name, value in classes.items() if name not in screen_classes}
            if any(before.read(name) != after.read(name) for name in extras):
                raise ValueError('Unscreened legacy family classes must remain byte-identical')
            classes = dict(screen_classes)
    return {'sourceJarSha256': sha256(source), 'candidateJarSha256': sha256(candidate),
            'candidateClasses': classes, 'changedEntries': changes,
            'unrelatedEntriesPreserved': True, 'compilationMetadataPreserved': True,
            'preservedLegacyFamilyClasses': extras, 'productionReady': False}


def load_screen(summary):
    protocol = read_json(summary.parent / 'protocol.json')
    result = read_json(summary)
    if (protocol.get('family') != FAMILY or protocol.get('mode') != 'research-legacy'
            or protocol.get('order') != [['baseline', 'candidate'], ['candidate', 'baseline'], ['baseline', 'candidate']]
            or result.get('complete') is not True or result.get('productionChanged') is not False
            or len(result.get('runs', [])) != 6):
        raise ValueError('Use the complete three-pair verified tokenizer screen')
    pairs, seen = [], set()
    for pair in range(1, 4):
        arms = {}
        for run in result['runs']:
            if run.get('pair') != pair:
                continue
            arm = run.get('arm')
            if arm not in ('baseline', 'candidate') or arm in arms:
                raise ValueError('Screen arms must be unique and complete')
            raw = read_json(summary.parent / f'{pair}-{arm}' / 'result.json')
            if raw != {key: value for key, value in run.items() if key not in ('pair', 'arm')}:
                raise ValueError('Raw offline result and summary differ')
            check_result(raw, 'research-legacy')
            expected_hash = protocol['candidateClasses'][MAIN] if arm == 'candidate' else protocol['baselineClassSha256']
            check_loaded(raw, FAMILY, expected_hash, arm == 'candidate')
            if raw.get('sourceQueries') != 1:
                raise ValueError('The single-consumer workload changed')
            cpu = raw.get('initializeProcessCpuMillis')
            if type(cpu) not in (int, float) or not 0 < cpu < float('inf'):
                raise ValueError('Positive finite CPU evidence is required')
            seen.add((pair, arm))
            arms[arm] = raw
        if set(arms) != {'baseline', 'candidate'}:
            raise ValueError('A complete paired screen is required')
        old, new = arms['baseline'], arms['candidate']
        row = {'pair': pair, 'digestEqual': old['digest'] == new['digest'],
               'allocationRatio': new['initializeAllocatedBytes'] / old['initializeAllocatedBytes'],
               'cpuRatio': new['initializeProcessCpuMillis'] / old['initializeProcessCpuMillis'],
               'retainedRatio': new['retainedCatalogBytes'] / old['retainedCatalogBytes']}
        if not row['digestEqual'] or row['allocationRatio'] > .8 or row['cpuRatio'] > 1.05 or row['retainedRatio'] > 1.05:
            raise ValueError('Tokenizer screen did not pass every paired gate')
        pairs.append(row)
    if len(seen) != 6:
        raise ValueError('Unexpected screen arms')
    return {'complete': True, 'productionChanged': False, 'candidateClasses': protocol['candidateClasses'],
            'runtimeJarSha256': protocol['runtimeJarSha256'], 'acceptance': {'screenPassed': True, 'pairs': pairs},
            'evidenceSha256': {'protocol': sha256(summary.parent / 'protocol.json'), 'summary': sha256(summary)},
            'productionReady': False}


def patch(source, classes, summary, output):
    screen = load_screen(summary)
    manifest = class_manifest(classes, FAMILY)
    if sha256(source) != screen['runtimeJarSha256'] or manifest != screen['candidateClasses']:
        raise ValueError('Artifact differs from the verified tokenizer screen')
    if output.exists():
        raise ValueError('Never overwrite an existing JAR')
    with zipfile.ZipFile(source) as original:
        entries = archive_entries(original)
        if not set(manifest).issubset(original.namelist()):
            raise ValueError('Do not add classes to the runtime')
        with zipfile.ZipFile(output, 'x') as target:
            for entry in entries:
                data = original.read(entry)
                if entry.filename in manifest:
                    data = (classes / entry.filename).read_bytes()
                    if hashlib.sha256(data).hexdigest() != manifest[entry.filename]:
                        raise ValueError('Candidate changed while freezing')
                target.writestr(entry, data)
    result = verify_overlay(source, output, screen_classes=screen['candidateClasses'])
    if result['candidateClasses'] != screen['candidateClasses']:
        raise ValueError('Patched classes differ from the offline screen')
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-jar', type=Path, required=True)
    parser.add_argument('--classes', type=Path, required=True)
    parser.add_argument('--screen', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    source, classes, screen = (path.resolve(strict=True) for path in (args.source_jar, args.classes, args.screen))
    output = args.output.resolve()
    if output.exists():
        raise ValueError('Use a new external evidence directory')
    evidence = load_screen(screen)
    if sha256(source) != evidence['runtimeJarSha256'] or class_manifest(classes, FAMILY) != evidence['candidateClasses']:
        raise ValueError('Do not prepare a JAR for a different runtime or tokenizer')
    output.mkdir(parents=True)
    report = patch(source, classes, screen, output / 'candidate.jar')
    (output / 'manifest.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    main()
