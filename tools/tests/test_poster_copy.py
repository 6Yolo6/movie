import importlib.util
import io
from pathlib import Path
import unittest
from unittest.mock import Mock, patch


PATH = Path(__file__).resolve().parents[1] / 'maintenance/poster_copy.py'
SPEC = importlib.util.spec_from_file_location('poster_copy', PATH)
COPY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(COPY)


class PosterCopyProtocolTest(unittest.TestCase):
    def test_limited_source_does_not_consume_the_following_object_header(self):
        stream = io.BytesIO(b'image{"finish":true}\n')
        limited = COPY.LimitedInput(stream, 5)
        self.assertEqual(b'im', limited.read(2))
        self.assertEqual(b'age', limited.read(65536))
        self.assertEqual(b'', limited.read())
        self.assertEqual(b'{"finish":true}\n', stream.readline())

    def test_truncated_body_is_an_error(self):
        limited = COPY.LimitedInput(io.BytesIO(b'bad'), 4)
        self.assertEqual(b'bad', limited.read())
        with self.assertRaises(OSError):
            limited.read()

    def reader(self, response):
        reader = COPY.SourceReader.__new__(COPY.SourceReader)
        reader.access = 'fixture-access'
        reader.secret = 'fixture-secret-for-offline-test'
        reader.region = 'us-east-1'
        reader.connection = Mock()
        reader.connection.getresponse.return_value = response
        return reader

    def test_opaque_public_key_is_signed_and_sent_only_to_the_bound_connection(self):
        response = Mock(status=200)
        reader = self.reader(response)
        self.assertIs(response, reader.get('tmdb/movie/1/poster.jpg'))
        arguments, options = reader.connection.request.call_args
        self.assertEqual(('GET', '/gying/tmdb/movie/1/poster.jpg'), arguments)
        self.assertEqual('127.0.0.1:9000', options['headers']['host'])
        self.assertTrue(options['headers']['authorization'].startswith('AWS4-HMAC-SHA256 '))

    def test_private_keys_and_path_traversal_never_reach_the_source(self):
        reader = self.reader(Mock(status=200))
        for key in ('private/secret.jpg', 'mv/../private.jpg', 'mv/x/../../private.png', 'https://elsewhere/image.jpg', 'manual/unknown.txt'):
            with self.assertRaises(ValueError):
                reader.get(key)
        reader.connection.request.assert_not_called()

    def test_listing_enforces_the_explicit_object_and_byte_budget(self):
        body = b'<ListBucketResult><Contents><Key>mv%2Ffixture%2Fposter.jpg</Key><Size>123</Size><ETag>opaque</ETag><LastModified>2026-12-09T00:00:00Z</LastModified></Contents><IsTruncated>false</IsTruncated></ListBucketResult>'
        reader = self.reader(Mock(status=200))
        response = Mock()
        response.read.return_value = body
        with patch.object(reader, 'get', return_value=response):
            rows = reader.inventory(1, 123)
            self.assertEqual('mv/fixture/poster.jpg', rows[0]['key'])
            self.assertEqual(123, rows[0]['bytes'])
            with self.assertRaises(RuntimeError):
                reader.inventory(1, 122)


if __name__ == '__main__':
    unittest.main()
