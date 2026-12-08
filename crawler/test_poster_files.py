import hashlib
import io
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
from datetime import datetime, timezone

from crawler.poster_files import FilePosterStore, Source, key_hash, representation


@unittest.skipUnless(os.name == 'posix' and os.getenv('POSTER_FILE_FIXTURE') == 'owned-linux-volume', 'Owned native Linux volume required')
class FilePosterStoreTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(dir='/poster-fixture')
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name) / 'files'
        self.store = FilePosterStore(str(self.root))

    def test_source_bytes_headers_and_validators_are_preserved(self):
        metadata = self.store.put('mv/fixture/poster.jpg', b'original', 'image/custom', etag='multipart-2', modified_millis=1700000000123,
                                  headers={'Content-Language': 'zh', 'X-Amz-Meta-Fixture': 'kept'})
        with self.store.open(metadata['key']) as image:
            image.verify()
            self.assertEqual(b'original', image.stream.read())
            self.assertEqual(metadata, image.metadata)
            self.assertEqual('multipart-2', image.metadata['etag'])
            self.assertEqual('kept', image.metadata['headers']['X-Amz-Meta-Fixture'])
        self.assertEqual(0o600, (self.root / 'metadata' / (key_hash(metadata['key']) + '.json')).stat().st_mode & 0o777)

    def test_default_etag_is_the_original_bytes_md5(self):
        metadata = self.store.put('mv/fixture/poster.jpg', b'original', 'image/jpeg')
        self.assertEqual(hashlib.md5(b'original', usedforsecurity=False).hexdigest(), metadata['etag'])

    def test_opaque_keys_do_not_become_filesystem_paths(self):
        key = '../../outside.png'
        self.store.put(key, b'image', 'image/png')
        self.assertFalse((self.root.parent / 'outside.png').exists())
        with self.store.open(key) as image:
            image.verify()

    def test_failed_origin_leaves_the_previous_complete_representation(self):
        key = 'mv/fixture/poster.jpg'
        self.store.put(key, b'old', 'image/jpeg')
        def failed(blob, proposed):
            self.assertEqual(b'new', blob.read_bytes())
            raise OSError('fixture origin outage')
        with self.assertRaises(OSError):
            self.store.put(key, b'new', 'image/jpeg', origin_writer=failed)
        with self.assertRaises(OSError):
            self.store.open(key)
        with self.assertRaises(OSError):
            self.store.put(key, b'another', 'image/jpeg')
        self.store.import_from(key, lambda: Source(io.BytesIO(b'old'), 3, representation('image/jpeg', 'old-etag', 1700000000000)))
        with self.store.open(key) as image:
            image.verify()
            self.assertEqual(b'old', image.stream.read())

    def test_mirror_commits_the_origin_representation(self):
        def origin(blob, proposed):
            self.assertEqual(b'image', blob.read_bytes())
            return representation('image/custom', 'origin-etag', 1700000000000, {'Content-Language': 'zh'})
        metadata = self.store.put('mv/fixture/poster.jpg', b'image', 'image/jpeg', origin_writer=origin)
        self.assertEqual('origin-etag', metadata['etag'])
        self.assertEqual('image/custom', metadata['contentType'])
        self.assertEqual(1700000000000, metadata['modifiedMillis'])

    def test_import_closes_the_reader_and_keeps_opaque_etags(self):
        source = io.BytesIO(b'imported')
        self.store.import_from('mv/import/poster.jpg', lambda: Source(source, 8, representation('image/jpeg', 'opaque-etag', 1700000000000)))
        self.assertTrue(source.closed)
        with self.store.open('mv/import/poster.jpg') as image:
            image.verify()
            self.assertEqual('opaque-etag', image.metadata['etag'])

    def test_wrong_length_and_missing_etag_are_not_published(self):
        with self.assertRaises(OSError):
            self.store.import_from('mv/short.jpg', lambda: Source(io.BytesIO(b'bad'), 4, representation('image/jpeg', 'etag', 1)))
        with self.assertRaises(OSError):
            self.store.import_from('mv/no-etag.jpg', lambda: Source(io.BytesIO(b'bad'), 3, representation('image/jpeg', None, 1)))
        self.assertFalse(self.store.exists('mv/short.jpg'))
        self.assertFalse(self.store.exists('mv/no-etag.jpg'))

    def test_an_open_reader_survives_replacement(self):
        key = 'mv/fixture/poster.jpg'
        self.store.put(key, b'old', 'image/jpeg')
        with self.store.open(key) as before:
            self.store.put(key, b'new', 'image/jpeg')
            before.verify()
            self.assertEqual(b'old', before.stream.read())
        with self.store.open(key) as after:
            after.verify()
            self.assertEqual(b'new', after.stream.read())

    def test_missing_lock_is_not_reported_as_a_missing_object(self):
        key = 'mv/fixture/poster.jpg'
        self.store.put(key, b'image', 'image/jpeg')
        stripe = int(key_hash(key)[-2:], 16) & 63
        (self.root / 'locks' / (str(stripe) + '.lock')).unlink()
        with self.assertRaises(OSError) as error:
            self.store.exists(key)
        self.assertNotIsInstance(error.exception, FileNotFoundError)

    def test_directory_replacement_and_header_injection_are_rejected(self):
        saved = self.root / 'saved'
        (self.root / 'blobs').rename(saved)
        (self.root / 'blobs').symlink_to(saved)
        with self.assertRaises(OSError):
            self.store.put('mv/bad.jpg', b'image', 'image/jpeg')
        for headers in ({'Set-Cookie': 'fixture-untrusted'}, {'Content-Language': 'zh\r\nInjected: true'}):
            with self.assertRaises(ValueError):
                representation('image/jpeg', 'etag', 1, headers)


@unittest.skipUnless(os.name == 'posix' and os.getenv('POSTER_FILE_FIXTURE') == 'owned-linux-volume', 'Owned native Linux volume required')
class CrawlerPosterAdapterTest(unittest.TestCase):
    def setUp(self):
        from crawler import gying_crawler
        self.source = gying_crawler
        self.temporary = tempfile.TemporaryDirectory(dir='/poster-fixture')
        self.addCleanup(self.temporary.cleanup)
        self.store = FilePosterStore(str(Path(self.temporary.name) / 'files'))
        for name, value in [('_POSTER_FILE_STORE', self.store), ('POSTER_WRITE_MODE', 'files'), ('IMAGE_SIZES', ('384',)),
                            ('IMAGE_EXTENSIONS', ('avif', 'png')), ('_BUCKET_READY', True)]:
            active = patch.object(self.source, name, value)
            active.start()
            self.addCleanup(active.stop)

    def test_files_mode_existing_lookup_needs_no_minio_or_network(self):
        self.store.put('mv/EXIST/384.avif', b'image', 'image/avif')
        with patch.object(self.source, 'get_minio_client') as minio, patch.object(self.source, 'get_image_session') as session:
            self.assertEqual('mv/EXIST/384.avif', self.source.upload_image_by_pattern('mv', 'EXIST'))
            minio.assert_not_called()
            session.assert_not_called()

    def test_downloaded_original_image_is_stored_without_minio(self):
        import requests
        body = b'\x89PNG\r\n\x1a\n' + bytes(16)
        response = requests.Response()
        response.status_code = 200
        response.raw = io.BytesIO(body)
        response.headers['Content-Type'] = 'image/png'
        session = Mock()
        session.get.return_value = response
        with patch.object(self.source, 'get_minio_client') as minio, patch.object(self.source, 'get_image_session', return_value=session):
            key = self.source.upload_image_by_pattern('mv', 'NEW')
        self.assertEqual('mv/NEW/384.png', key)
        with self.store.open(key) as image:
            image.verify()
            self.assertEqual(body, image.stream.read())
        minio.assert_not_called()

    def test_mirror_uses_the_written_origin_etag_and_timestamp(self):
        client = Mock()
        client.put_object.return_value.etag = 'origin-etag'
        client.stat_object.return_value = Mock(etag='origin-etag', size=5, content_type='image/jpeg',
                                               last_modified=datetime(2026, 12, 9, tzinfo=timezone.utc),
                                               metadata={'x-amz-meta-fixture': 'kept'})
        with patch.object(self.source, 'POSTER_WRITE_MODE', 'mirror'):
            self.source.store_poster_object(client, 'mv/mirror/poster.jpg', b'image', 'image/jpeg')
        with self.store.open('mv/mirror/poster.jpg') as image:
            image.verify()
            self.assertEqual('origin-etag', image.metadata['etag'])
            self.assertEqual('kept', image.metadata['headers']['x-amz-meta-fixture'])

    def test_existing_minio_object_is_copied_before_returning_a_key(self):
        class Response(io.BytesIO):
            headers = {'content-type': 'image/jpeg', 'content-length': '5', 'etag': '"existing-etag"', 'last-modified': 'Tue, 14 Nov 2023 22:13:20 GMT'}
            def release_conn(self):
                self.released = True
        response = Response(b'image')
        client = Mock()
        client.list_objects.return_value = [Mock(object_name='mv/EXIST/384.avif')]
        client.get_object.return_value = response
        with patch.object(self.source, 'POSTER_WRITE_MODE', 'mirror'), patch.object(self.source, 'get_minio_client', return_value=client):
            self.assertEqual('mv/EXIST/384.avif', self.source.upload_image_by_pattern('mv', 'EXIST'))
        self.assertTrue(response.closed)
        self.assertTrue(response.released)
        with self.store.open('mv/EXIST/384.avif') as image:
            image.verify()
            self.assertEqual('existing-etag', image.metadata['etag'])

    def test_existing_mirror_failure_does_not_return_an_unmirrored_key(self):
        client = Mock()
        client.list_objects.return_value = [Mock(object_name='mv/EXIST/384.avif')]
        client.get_object.side_effect = OSError('fixture unavailable')
        with patch.object(self.source, 'POSTER_WRITE_MODE', 'mirror'), patch.object(self.source, 'get_minio_client', return_value=client):
            self.assertIsNone(self.source.upload_image_by_pattern('mv', 'EXIST'))
        self.assertFalse(self.store.exists('mv/EXIST/384.avif'))

    def test_unknown_write_mode_is_rejected_before_network_io(self):
        with patch.object(self.source, 'POSTER_WRITE_MODE', 'unknown'), patch.object(self.source, 'get_minio_client') as minio:
            self.assertIsNone(self.source.upload_image_by_pattern('mv', 'EXIST'))
            minio.assert_not_called()


@unittest.skipUnless(os.getenv('POSTER_MINIO_FIXTURE') == 'owned-network-none', 'Owned MinIO fixture required')
class RealMinioPosterAdapterTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        import re
        from minio import Minio
        run_id = os.environ['POSTER_FIXTURE_RUN_ID']
        if not re.fullmatch('[0-9a-f]{12}', run_id) or os.environ['POSTER_FILE_FIXTURE_ROOT'] != '/poster-fixture':
            raise RuntimeError('Owned fixture target required')
        if os.name != 'posix' or Path('/poster-fixture/.fixture-run-id').read_text() != run_id:
            raise RuntimeError('Fixture ownership marker does not match')
        cls.bucket = 'python-poster-fixture-' + run_id
        cls.client = Minio('127.0.0.1:9000', secure=False, access_key=os.environ['POSTER_MINIO_FIXTURE_ACCESS'],
                           secret_key=os.environ['POSTER_MINIO_FIXTURE_SECRET'])
        if not cls.client.bucket_exists(cls.bucket):
            cls.client.make_bucket(cls.bucket)

    def setUp(self):
        from crawler import gying_crawler
        self.source = gying_crawler
        self.temporary = tempfile.TemporaryDirectory(dir='/poster-fixture')
        self.addCleanup(self.temporary.cleanup)
        self.store = FilePosterStore(str(Path(self.temporary.name) / 'files'))
        for name, value in [('_POSTER_FILE_STORE', self.store), ('POSTER_WRITE_MODE', 'mirror'), ('MINIO_BUCKET', self.bucket)]:
            active = patch.object(self.source, name, value)
            active.start()
            self.addCleanup(active.stop)

    def test_new_mirror_matches_the_real_minio_representation(self):
        key = 'mv/real/new.jpg'
        self.source.store_poster_object(self.client, key, b'image', 'image/jpeg')
        origin = self.client.stat_object(self.bucket, key)
        with self.store.open(key) as image:
            image.verify()
            self.assertEqual(b'image', image.stream.read())
            self.assertEqual(origin.etag, image.metadata['etag'])
            self.assertEqual(int(origin.last_modified.timestamp() * 1000), image.metadata['modifiedMillis'])
            self.assertEqual(origin.content_type, image.metadata['contentType'])

    def test_existing_import_uses_one_get_snapshot_and_preserves_user_metadata(self):
        key = 'mv/real/import.jpg'
        self.client.put_object(self.bucket, key, io.BytesIO(b'original'), 8, content_type='image/custom', metadata={'fixture': 'preserved'})
        self.source.mirror_existing_poster(self.client, key)
        with self.store.open(key) as image:
            image.verify()
            self.assertEqual(b'original', image.stream.read())
            self.assertEqual('image/custom', image.metadata['contentType'])
            self.assertEqual('preserved', {name.lower(): value for name, value in image.metadata['headers'].items()}['x-amz-meta-fixture'])


if __name__ == '__main__':
    unittest.main()
