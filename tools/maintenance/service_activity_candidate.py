import argparse
import ast
import hashlib
import json
from pathlib import Path
import subprocess


from service_activity_check import SERVICES, docker, identity


SOURCE_BASE = 'a01a29f'
PUBLISHER_BASE = 'a01a29f'
SOURCE_UNITS = ('BoundedThreadingHTTPServer', 'serve_source', 'GyingSourceApiHandler')


def unit(text, name):
    lines = text.splitlines(keepends=True)
    for node in ast.parse(text).body:
        if isinstance(node, (ast.ClassDef, ast.FunctionDef)) and node.name == name:
            return ''.join(lines[node.lineno - 1:node.end_lineno])
    raise ValueError('Expected source unit is missing: ' + name)


def source_overlay(live, committed, current):
    if live != committed:
        raise ValueError('Live source no longer matches the reviewed production source baseline')
    result = live
    for name in SOURCE_UNITS:
        original = unit(live, name)
        replacement = unit(current, name)
        if result.count(original) != 1:
            raise ValueError('Source activity unit must occur exactly once')
        result = result.replace(original, replacement, 1)
    anchor = 'from urllib.parse import parse_qs, urlparse, urljoin, unquote\n'
    addition = 'if __package__:\n    from .service_activity import ActivityMonitor\nelse:\n    from service_activity import ActivityMonitor\n'
    if result.count(anchor) != 1:
        raise ValueError('Source import boundary changed')
    result = result.replace(anchor, anchor + addition, 1)
    for unwanted in ('POSTER_WRITE_MODE', 'get_poster_file_store', 'store_poster_object'):
        if unwanted in result:
            raise ValueError('A rejected storage candidate entered the source overlay')
    ast.parse(result)
    return result


def production_text(role, name):
    container = SERVICES[role]
    raw = docker(['exec', container, 'cat', '/app/' + name])
    return raw.decode('utf-8').replace('\r\n', '\n'), hashlib.sha256(raw).hexdigest()


def committed_text(root, reference, name):
    return subprocess.check_output(['git', '-C', str(root), 'show', reference + ':' + name]).decode('utf-8').replace('\r\n', '\n')


def overlay_tag(role, base_image, files):
    if role not in SERVICES or not files:
        raise ValueError('A candidate tag requires a known service and its complete overlay')
    fingerprint = hashlib.sha256(json.dumps({'base': base_image, 'files': files}, sort_keys=True).encode()).hexdigest()
    return 'gying-service-activity-' + role + ':' + fingerprint[:20]


def main():
    parser = argparse.ArgumentParser(description='Prepare only reviewed activity overlays on immutable deployed source/publisher images')
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--build', action='store_true')
    parser.add_argument('--role', choices=('source', 'publisher'), action='append')
    args = parser.parse_args()
    roles = args.role or ['source', 'publisher']
    if len(set(roles)) != len(roles):
        raise ValueError('Select each service at most once')
    root = Path(subprocess.check_output(['git', 'rev-parse', '--show-toplevel'], text=True).strip())
    output = args.output.resolve()
    if output.exists():
        raise ValueError('Refusing to overwrite a candidate')
    production = {role: identity(name) for role, name in SERVICES.items()}
    prepared = {}
    live_hashes = {}
    if 'source' in roles:
        live, live_hashes['crawler/gying_crawler.py'] = production_text('source', 'gying_crawler.py')
        prepared['crawler/gying_crawler.py'] = source_overlay(live,
            committed_text(root, SOURCE_BASE, 'crawler/gying_crawler.py'),
            (root / 'crawler/gying_crawler.py').read_text(encoding='utf-8'))
        prepared['crawler/service_activity.py'] = (root / 'crawler/service_activity.py').read_text(encoding='utf-8')
    if 'publisher' in roles:
        for name in ['index.mjs', 'weibo-sso-login.mjs']:
            live, live_hashes['social-publisher/' + name] = production_text('publisher', name)
            if live != committed_text(root, PUBLISHER_BASE, 'social-publisher/' + name):
                raise ValueError('Publisher baseline differs from the reviewed committed module')
            prepared['social-publisher/' + name] = (root / 'social-publisher' / name).read_text(encoding='utf-8')
        prepared['social-publisher/service-activity.mjs'] = (root / 'social-publisher/service-activity.mjs').read_text(encoding='utf-8')
        prepared['social-publisher/Dockerfile'] = (root / 'social-publisher/Dockerfile').read_text(encoding='utf-8')
        for path in (root / 'social-publisher').glob('*.test.mjs'):
            prepared['social-publisher/' + path.name] = path.read_text(encoding='utf-8')
        for name in ['security.mjs', 'publish-task.mjs', 'publish-qq.mjs', 'weibo-web.mjs']:
            live, live_hashes['social-publisher/' + name] = production_text('publisher', name)
            if live != committed_text(root, PUBLISHER_BASE, 'social-publisher/' + name):
                raise ValueError('Unchanged publisher dependency differs from HEAD')
            prepared['social-publisher/' + name] = live
    if 'source' in roles:
        for name in ['test_gying_crawler.py', 'test_bounded_site_get.py', 'test_gying_shutdown.py', 'test_service_activity.py']:
            prepared['crawler/' + name] = (root / 'crawler' / name).read_text(encoding='utf-8')
    manifest = {'base': production, 'sourceBaseCommit': SOURCE_BASE, 'publisherBaseCommit': PUBLISHER_BASE,
                'liveHashes': live_hashes,
                'files': {name: hashlib.sha256(text.encode('utf-8')).hexdigest() for name, text in prepared.items()},
                'images': {}, 'productionChanged': None, 'productionReady': False}
    output.mkdir(parents=True)
    try:
        for name, text in prepared.items():
            destination = output / 'source' / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes(text.encode('utf-8'))
        build_roles = [('source', 'crawler', 'gying:gying', ['gying_crawler.py', 'service_activity.py']),
                       ('publisher', 'social-publisher', 'node:node', ['index.mjs', 'weibo-sso-login.mjs', 'service-activity.mjs'])]
        for role, directory, user, names in [item for item in build_roles if item[0] in roles]:
            dockerfile = output / ('Dockerfile.' + role)
            base_tag = 'gying-service-activity-base-' + role + ':' + production[role]['image'].split(':')[1][:12]
            docker(['image', 'tag', production[role]['image'], base_tag])
            if json.loads(docker(['image', 'inspect', base_tag]))[0]['Id'] != production[role]['image']:
                raise RuntimeError('Local activity base tag did not resolve to the frozen image')
            lines = ['FROM ' + base_tag]
            lines.extend('COPY --chown=' + user + ' source/' + directory + '/' + name + ' /app/' + name for name in names)
            dockerfile.write_bytes(('\n'.join(lines) + '\n').encode())
            if args.build:
                overlay_files = {directory + '/' + name: manifest['files'][directory + '/' + name] for name in names}
                tag = overlay_tag(role, production[role]['image'], overlay_files)
                image = docker(['build', '--network', 'none', '--pull=false', '-f', str(dockerfile), '-t', tag, str(output)], timeout=180)
                (output / ('build-' + role + '.log')).write_bytes(image)
                digest = json.loads(docker(['image', 'inspect', tag]))[0]['Id']
                manifest['images'][role] = {'tag': tag, 'id': digest}
    finally:
        manifest['productionChanged'] = {role: identity(name) for role, name in SERVICES.items()} != production
        (output / 'candidate.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if manifest['productionChanged']:
        raise RuntimeError('Production identity changed during candidate preparation')
    print(json.dumps({'candidate': str(output / 'candidate.json'), 'images': manifest['images'],
                      'productionChanged': manifest['productionChanged'], 'productionReady': False}, ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
