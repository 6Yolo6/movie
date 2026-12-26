"""Run explicitly inside an offline source image with a writable /tmp and OpenSSL."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import MagicMock, Mock, patch


LOOPBACK = '127.0.0.1'
SOURCE_ORIGINS = {
    '623f727769a1c8963438504d4e92f9cf7de6fc38deb844e2dfc320b4913d11c3': 'https://s.tutu.pm',
    '61f3c025dc4c9f79eb812a8262fd5af6ccd2a551a309e16e767536decf237a6e': 'https://img.1234cdn.com',
}
VARIANTS = [f'{size}.{extension}' for size in ('384', '256') for extension in ('avif', 'webp', 'jpg', 'png')]
IMAGES = {
    'avif': (b'\x00\x00\x00\x1cftypavif', 'image/avif'),
    'webp': (b'RIFF\x00\x00\x00\x00WEBP', 'image/webp'),
    'jpg': (b'\xff\xd8\xff', 'image/jpeg'),
    'png': (b'\x89PNG\r\n\x1a\n', 'image/png'),
}


@contextmanager
def serving(server):
    with server:
        thread = threading.Thread(target=server.serve_forever, args=(0.02,))
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()


class ImageHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        origin = self.server
        with origin.lock:
            origin.paths.append(self.path)
            action = origin.actions.pop(0) if origin.actions else 'unexpected'
        if action == 'slow':
            origin.done.wait(31)
            return
        if action == 'concurrent':
            origin.barrier.wait(5)
            action = 'jpg'
        if action == 'missing':
            self.send_error(404)
            return
        if action == 'unexpected':
            self.send_error(500)
            return
        body = IMAGES[action][0] + b'fixture'
        self.send_response(200)
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Content-Type', 'application/octet-stream')
        self.end_headers()
        self.wfile.write(body)


class ImageOrigin(ThreadingHTTPServer):
    daemon_threads = False

    def __init__(self, context):
        super().__init__((LOOPBACK, 0), ImageHandler)
        self.context = context
        self.actions = []
        self.paths = []
        self.accepted = 0
        self.done = threading.Event()
        self.lock = threading.Lock()
        self.barrier = threading.Barrier(2)

    def get_request(self):
        connection, address = super().get_request()
        connection.settimeout(5)
        self.accepted += 1
        with self.lock:
            eof = self.actions[:1] == ['eof']
            if eof:
                self.actions.pop(0)
        if eof:
            with connection:
                connection.recv(4096)
            raise OSError('Fixture closed during handshake')
        return self.context.wrap_socket(connection, server_side=True), address


class PosterTransportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if {name for _, name in socket.if_nameindex()} != {'lo'} or os.geteuid() == 0:
            raise RuntimeError('Requires an unprivileged container with --network none')
        sys.path.insert(0, '/app')
        import gying_crawler as source

        cls.source = source
        source_sha = hashlib.sha256(Path(source.__file__).read_bytes()).hexdigest()
        if source_sha not in SOURCE_ORIGINS:
            raise RuntimeError('The cached production source does not match the frozen TLS fixture baseline')
        cls.image_prefix = SOURCE_ORIGINS[source_sha] + '/img/mv/fixture/'
        directory = Path(cls.enterClassContext(tempfile.TemporaryDirectory(dir='/tmp')))
        cls.certificate = str(directory / 'loopback.pem')
        key = str(directory / 'ephemeral.key')
        subprocess.run(['openssl', 'req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256',
                        '-noenc', '-days', '1', '-subj', '/CN=localhost', '-addext', 'subjectAltName=IP:127.0.0.1',
                        '-keyout', key, '-out', cls.certificate], check=True, capture_output=True, timeout=5)
        cls.context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        cls.context.load_cert_chain(cls.certificate, key)
        print(json.dumps({'sourceSha256': source_sha,
                          'python': sys.version.split()[0], 'tls': ssl.OPENSSL_VERSION,
                          'requests': source.requests.__version__}), flush=True)

    def setUp(self):
        self.started = time.monotonic()
        source = self.source
        self.assertEqual((5, 30, 3), (source.IMAGE_CONNECT_TIMEOUT, source.IMAGE_READ_TIMEOUT, source.IMAGE_MAX_ATTEMPTS))
        self.origin = self.enterContext(serving(ImageOrigin(self.context)))
        self.addCleanup(self.origin.done.set)
        self.attempts = []
        self.transport_errors = []
        self.trust = self.certificate
        self.token = secrets.token_hex(16)
        self.db = MagicMock()
        self.databases = [self.db]
        self.cursor = self.db.cursor.return_value.__enter__.return_value
        self.cursor.fetchone.return_value = None
        self.storage = MagicMock()
        self.storage.list_objects.return_value = []
        self.metadata = Mock(return_value={'title': 'Fixture'})
        self.connect = Mock(return_value=self.db)
        pool = source.DbConnectionPool()
        self.addCleanup(pool.close_all)
        self.enterContext(patch.multiple(source, API_TOKEN=self.token, _DB_POOL=pool, _BUCKET_READY=True,
                                        get_db_connection=self.connect, get_minio_client=lambda: self.storage,
                                        fetch_movie_metadata=self.metadata, _IMAGE_SESSION=None))
        self.enterContext(patch.object(source, 'print', lambda *args, **kwargs: None, create=True))
        session = source.get_image_session()
        self.addCleanup(session.close)
        session.trust_env = False
        original_get = session.get

        def local_get(url, **options):
            self.assertTrue(url.startswith(self.image_prefix))
            path = url.removeprefix(self.image_prefix)
            self.attempts.append(path)
            if path not in VARIANTS or options['timeout'] != (5, 30) or not options['stream']:
                raise AssertionError('Unexpected download contract')
            try:
                return original_get(f'https://{LOOPBACK}:{self.origin.server_port}/img/mv/fixture/{path}',
                                    verify=self.trust, **options)
            except source.requests.RequestException as error:
                category = next((name for name in ('SSLEOFError', 'CERTIFICATE_VERIFY_FAILED') if name in str(error)),
                                type(error).__name__)
                self.transport_errors.append(category)
                raise

        self.enterContext(patch.object(session, 'get', local_get))
        self.enterContext(patch.dict(os.environ, GYING_ACTIVITY_ENABLED='true'))
        self.api = self.enterContext(serving(source.BoundedThreadingHTTPServer((LOOPBACK, 0), source.GyingSourceApiHandler)))
        self.server_errors = []
        self.api.handle_error = lambda *args: self.server_errors.append(sys.exception())

    def tearDown(self):
        deadline = time.monotonic() + 5
        while self.api.activity.snapshot()['connections'] and time.monotonic() < deadline:
            time.sleep(0.01)
        snapshot = self.api.activity.snapshot()
        self.assertEqual((0, 0), (snapshot['active'], snapshot['connections']))
        self.assertEqual(len(self.attempts), self.origin.accepted)
        self.assertFalse(self.origin.actions)
        self.assertTrue(all(isinstance(error, ConnectionError) for error in self.server_errors))
        print(json.dumps({'case': self._testMethodName, 'attempts': self.attempts,
                          'tlsFailures': self.transport_errors, 'imageHttpRequests': len(self.origin.paths),
                          'puts': self.storage.put_object.call_count,
                          'commits': sum(db.commit.call_count for db in self.databases),
                          'rollbacks': sum(db.rollback.call_count for db in self.databases),
                          'ingest': snapshot['requests']['POST:ingest'],
                          'elapsedSeconds': round(time.monotonic() - self.started, 3)}), flush=True)

    def post(self, status=200, timeout=40, reset_after=None):
        connection = http.client.HTTPConnection(LOOPBACK, self.api.server_port, timeout=timeout)
        try:
            connection.request('POST', '/ingest', json.dumps({'typeCode': 'mv', 'mid': 'fixture', 'includeResources': False}),
                               {'Connection': 'close', 'X-Internal-Token': self.token})
            if reset_after is not None:
                self.assertTrue(reset_after.wait(5))
                connection.sock.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack('ii', 1, 0))
                return
            response = connection.getresponse()
            self.assertEqual(status, response.status)
            return json.loads(response.read())
        finally:
            connection.close()

    def check_writes(self, count, extension, size='384', start=0):
        self.assertEqual(count, self.storage.put_object.call_count)
        for call in self.storage.put_object.call_args_list[start:]:
            prefix, mime = IMAGES[extension]
            body = prefix + b'fixture'
            self.assertEqual(f'mv/fixture/{size}.{extension}', call.args[1])
            self.assertEqual((body, len(body), mime), (call.args[2].getvalue(), call.args[3], call.kwargs['content_type']))

    def test_existing_object(self):
        self.storage.list_objects.return_value = [Mock(object_name='mv/fixture/256.png')]
        self.assertEqual('mv/fixture/256.png', self.post()['posterUrl'])
        self.assertFalse(self.attempts)
        self.storage.put_object.assert_not_called()
        self.db.commit.assert_called_once()

    def test_format_priority_and_fallback(self):
        for index, extension in enumerate(IMAGES):
            with self.subTest(extension=extension):
                self.origin.actions = ['missing'] * index + [extension]
                self.assertEqual(f'mv/fixture/384.{extension}', self.post()['posterUrl'])
                self.assertEqual(VARIANTS[:index + 1], self.attempts[-index - 1:])
                self.check_writes(index + 1, extension, start=index)
        self.assertEqual(4, self.db.commit.call_count)

    def test_final_retry_after_tls_eof(self):
        self.origin.actions = ['eof'] * 23 + ['png']
        self.assertEqual('mv/fixture/256.png', self.post()['posterUrl'])
        self.assertEqual([path for path in VARIANTS for _ in range(3)], self.attempts)
        self.assertEqual(['SSLEOFError'] * 23, self.transport_errors)
        self.assertEqual(['/img/mv/fixture/256.png'], self.origin.paths)
        self.check_writes(1, 'png', '256')
        self.db.commit.assert_called_once()

    def test_certificate_rejection_preserves_old_poster(self):
        self.trust = True
        self.cursor.fetchone.side_effect = [{'id': 'fixture', 'status': 'ACTIVE'}, None]
        self.assertFalse(self.post()['posterStored'])
        self.assertEqual(['CERTIFICATE_VERIFY_FAILED'] * 24, self.transport_errors)
        self.assertFalse(self.origin.paths)
        self.storage.put_object.assert_not_called()
        upsert, = [call for call in self.cursor.execute.call_args_list if 'INSERT INTO movie_metadata' in call.args[0]]
        statement, values = upsert.args
        self.assertIn('poster_url=COALESCE(VALUES(poster_url),poster_url)', ''.join(statement.split()))
        columns = statement.split('(', 1)[1].split(')', 1)[0].split(',')
        self.assertIsNone(values[[name.strip() for name in columns].index('poster_url')])
        self.db.commit.assert_called_once()

    def test_same_key_in_flight(self):
        second = MagicMock()
        self.databases.append(second)
        second.cursor.return_value.__enter__.return_value.fetchone.return_value = None
        self.connect.side_effect = [self.db, second]
        self.origin.actions = ['concurrent', 'concurrent']
        with ThreadPoolExecutor(max_workers=2) as workers:
            results = list(workers.map(lambda _: self.post(), range(2)))
        self.assertEqual(['mv/fixture/384.jpg'] * 2, [result['posterUrl'] for result in results])
        self.assertEqual(['384.avif'] * 2, self.attempts)
        self.check_writes(2, 'jpg')
        self.db.commit.assert_called_once()
        second.commit.assert_called_once()
        self.assertEqual(2, self.api.activity.snapshot()['peakActive'])

    def test_database_unavailable(self):
        self.connect.side_effect = RuntimeError('Database unavailable')
        self.post(502)
        self.metadata.assert_not_called()
        self.storage.list_objects.assert_not_called()
        self.assertFalse(self.attempts)

    def test_deleted_and_merged_identities_rollback_after_upload(self):
        for movie, identity in (({'id': 'fixture', 'status': 'DELETED'}, None),
                                (None, {'movie_id': 'canonical', 'external_id': 'fixture'})):
            self.origin.actions = ['avif']
            self.cursor.fetchone.side_effect = [movie, identity]
            self.post(400)
        self.check_writes(2, 'avif')
        self.assertEqual(2, self.db.rollback.call_count)
        self.db.commit.assert_not_called()

    def wait_for_abort(self):
        deadline = time.monotonic() + 8
        while self.api.activity.snapshot()['active'] and time.monotonic() < deadline:
            time.sleep(0.01)
        row = self.api.activity.snapshot()['requests']['POST:ingest']
        self.assertEqual((1, 1, 1, 1), (row['started'], row['finished'], row['aborted'], row['5xx']))
        self.db.commit.assert_called_once()
        self.db.rollback.assert_not_called()
        self.check_writes(1, 'webp')

    def test_disconnect_after_commit(self):
        committed = threading.Event()
        release = threading.Event()
        self.origin.actions = ['webp']
        original = self.source.GyingSourceApiHandler.send_json

        def after_commit(handler, status, payload):
            if status == 200:
                self.db.commit.assert_called_once()
                committed.set()
                release.wait(5)
            original(handler, status, payload)

        with patch.object(self.source.GyingSourceApiHandler, 'send_json', after_commit):
            try:
                self.post(reset_after=committed)
            finally:
                release.set()
            self.wait_for_abort()

    def test_caller_times_out_before_successful_commit(self):
        self.origin.actions = ['slow'] * 4 + ['webp']
        with self.assertRaises(TimeoutError):
            self.post(timeout=120)
        self.db.commit.assert_not_called()
        self.wait_for_abort()
        self.assertEqual(['384.avif'] * 3 + ['384.webp'] * 2, self.attempts)
        self.assertEqual(['ReadTimeout'] * 4, self.transport_errors)


if __name__ == '__main__':
    unittest.main(verbosity=2)
