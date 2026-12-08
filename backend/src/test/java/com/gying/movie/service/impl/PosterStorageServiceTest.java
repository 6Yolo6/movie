package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.MinioClient;
import io.minio.ObjectWriteResponse;
import io.minio.PutObjectArgs;
import io.minio.StatObjectResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.ZonedDateTime;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Headers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PosterStorageServiceTest {
    @TempDir Path directory;
    private final byte[] bytes = new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff, 1, 2, 3};
    private final MinioClient minio = mock(MinioClient.class);
    private final RestTemplate rest = new RestTemplate();
    private final AtomicReference<byte[]> uploaded = new AtomicReference<>();
    private PosterStorageService service;
    private FilePosterStore files;

    @BeforeEach
    void initialize() throws Exception {
        var builder = mock(RestTemplateBuilder.class);
        when(builder.build()).thenReturn(rest);
        service = new PosterStorageService(builder, "minio:9000", "fixture-access", "fixture-secret", "gying", false);
        files = new FilePosterStore(directory.resolve("files"), new ObjectMapper(), Clock.systemUTC(), path -> { }, phase -> { });
        ReflectionTestUtils.setField(service, "minioClient", minio);
        ReflectionTestUtils.setField(service, "fileStore", files);
        when(minio.bucketExists(any())).thenReturn(true);
        var written = mock(ObjectWriteResponse.class);
        when(written.etag()).thenReturn("source-etag");
        when(minio.putObject(any())).thenAnswer(call -> {
            PutObjectArgs request = call.getArgument(0);
            uploaded.set(request.stream().readAllBytes());
            return written;
        });
        var observed = mock(StatObjectResponse.class);
        when(observed.etag()).thenReturn("source-etag");
        when(observed.size()).thenReturn((long) bytes.length);
        when(observed.contentType()).thenReturn("image/jpeg");
        when(observed.lastModified()).thenReturn(ZonedDateTime.parse("2026-12-09T00:00:00Z"));
        when(observed.headers()).thenReturn(new Headers.Builder().add("X-Amz-Meta-Fixture", "preserved").add("Content-Type", "image/jpeg").build());
        when(minio.statObject(any())).thenReturn(observed);
    }

    private MockMultipartFile upload() { return new MockMultipartFile("file", "source.jpg", "image/jpeg", bytes); }
    private void mode(String mode) { ReflectionTestUtils.setField(service, "writeMode", mode); service.validateStorageMode(); }

    @Test
    void defaultWritesKeepTheOriginalMinioPathAndSkipFileIo() throws Exception {
        String key = service.storeUploadedPoster("fixture", upload());
        assertTrue(key.matches("manual/fixture/poster-.*\\.jpg"));
        assertArrayEquals(bytes, uploaded.get());
        verify(minio, never()).statObject(any());
        assertFalse(files.exists(key));
    }

    @Test
    void mirrorReturnsOnlyAfterBothRepresentationsAreComplete() throws Exception {
        mode("mirror");
        String key = service.storeUploadedPoster("fixture", upload());
        try (var image = files.open(key)) {
            image.verify();
            assertEquals("source-etag", image.metadata().etag());
            assertEquals(ZonedDateTime.parse("2026-12-09T00:00:00Z").toInstant().toEpochMilli(), image.metadata().modifiedMillis());
            assertEquals("preserved", image.metadata().headers().get("X-Amz-Meta-Fixture"));
        }
        assertArrayEquals(bytes, uploaded.get());
    }

    @Test
    void filesModeDoesNotUseMinioCredentialsOrNetwork() throws Exception {
        mode("files");
        String key = service.storeUploadedPoster("fixture", upload());
        try (var image = files.open(key)) { image.verify(); }
        verifyNoInteractions(minio);
    }

    @Test
    void mirrorFailureDoesNotPublishANewFileOrReportAnUploadSuccess() throws Exception {
        mode("mirror");
        when(minio.statObject(any())).thenThrow(new java.io.IOException("fixture origin outage"));
        assertThrows(IllegalArgumentException.class, () -> service.storeUploadedPoster("fixture", upload()));
        try (var entries = Files.list(directory.resolve("files/metadata"))) { assertEquals(0, entries.count()); }
    }

    @Test
    void tmdbAndSeasonWritersUseTheSameAdapter() throws Exception {
        mode("files");
        var server = MockRestServiceServer.bindTo(rest).build();
        server.expect(requestTo("https://image.tmdb.org/t/p/w500/source.jpg")).andRespond(withSuccess(bytes, org.springframework.http.MediaType.IMAGE_JPEG));
        server.expect(requestTo("https://image.tmdb.org/t/p/w500/season.jpg")).andRespond(withSuccess(bytes, org.springframework.http.MediaType.IMAGE_JPEG));
        assertEquals("tmdb/movie/1/poster.jpg", service.storeTmdbPoster("movie", 1L, "/source.jpg"));
        assertEquals("tmdb/tv/2/season-3/poster.jpg", service.storeTmdbSeasonPoster(2L, 3, "/season.jpg"));
        assertTrue(files.exists("tmdb/movie/1/poster.jpg"));
        assertTrue(files.exists("tmdb/tv/2/season-3/poster.jpg"));
        verifyNoInteractions(minio);
        server.verify();
    }

    @Test
    void unsupportedModesOrMissingFileStorageFailDuringConfiguration() {
        ReflectionTestUtils.setField(service, "writeMode", "unknown");
        assertThrows(IllegalArgumentException.class, service::validateStorageMode);
        ReflectionTestUtils.setField(service, "writeMode", "mirror");
        ReflectionTestUtils.setField(service, "fileStore", null);
        assertThrows(IllegalStateException.class, service::validateStorageMode);
    }
}
