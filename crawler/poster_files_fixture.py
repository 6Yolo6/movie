import base64
import json
import os
from pathlib import Path
import time

from crawler.poster_files import FilePosterStore


def main():
    if os.getenv('POSTER_FILE_FIXTURE') != 'owned-linux-volume' or os.getenv('POSTER_FILE_FIXTURE_ROOT') != '/poster-fixture':
        raise RuntimeError('Owned fixture volume is required')
    parent = Path('/poster-fixture')
    if (parent / '.fixture-run-id').read_text() != os.environ['POSTER_FIXTURE_RUN_ID']:
        raise RuntimeError('Fixture ownership marker does not match')
    mailbox = parent / 'interop'
    requests = mailbox / 'requests'
    responses = mailbox / 'responses'
    requests.mkdir(parents=True, mode=0o700)
    responses.mkdir(mode=0o700)
    stores = {}
    (mailbox / 'ready').write_text('ready')
    while not (mailbox / 'stop').exists():
        for request in sorted(requests.glob('*.json')):
            try:
                document = json.loads(request.read_text())
                root = Path(document['root'])
                if not root.is_absolute() or root.parent != parent or root.name == 'interop':
                    raise RuntimeError('Unsafe fixture storage root')
                store = stores.setdefault(str(root), None)
                if store is None:
                    store = stores[str(root)] = FilePosterStore(str(root))
                if document['action'] == 'put':
                    metadata = store.put(document['key'], base64.b64decode(document['body']), document['contentType'],
                                         etag=document.get('etag'), modified_millis=document['modifiedMillis'], headers=document.get('headers'))
                    result = {'ok': True, 'metadata': metadata}
                elif document['action'] == 'read':
                    with store.open(document['key']) as image:
                        image.verify()
                        result = {'ok': True, 'metadata': image.metadata, 'body': base64.b64encode(image.stream.read()).decode('ascii')}
                elif document['action'] == 'mirror-failure':
                    def failed_origin(blob, proposed):
                        raise OSError('fixture origin response lost')
                    try:
                        store.put(document['key'], b'new', 'image/jpeg', origin_writer=failed_origin)
                    except OSError:
                        result = {'ok': True, 'pendingExpected': True}
                    else:
                        raise RuntimeError('Fixture mirror failure was not raised')
                else:
                    raise ValueError('Unknown fixture action')
            except Exception as failure:
                result = {'ok': False, 'failureType': type(failure).__name__}
            temporary = responses / (request.stem + '.tmp')
            temporary.write_text(json.dumps(result, ensure_ascii=False))
            temporary.replace(responses / request.name)
            request.unlink()
        time.sleep(0.02)


if __name__ == '__main__':
    main()
