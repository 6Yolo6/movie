package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "POSTER_MINIO_FIXTURE", matches = "owned-network-none")
class PosterStorageMinioTest {
    private static MinioClient minio;
    private static String bucket;
    private final byte[] bytes = new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff, 1, 2, 3};

    @BeforeAll
    static void initialize() throws Exception {
        assertEquals("/poster-fixture", System.getenv("POSTER_FILE_FIXTURE_ROOT"));
        assertEquals("Linux", System.getProperty("os.name"));
        String id = System.getenv("POSTER_FIXTURE_RUN_ID");
        assertTrue(id != null && id.matches("[0-9a-f]{12}"));
        assertEquals(id, Files.readString(Path.of("/poster-fixture/.fixture-run-id")));
        bucket = "poster-fixture-" + id;
        minio = MinioClient.builder().endpoint("http://127.0.0.1:9000")
                .credentials(System.getenv("POSTER_MINIO_FIXTURE_ACCESS"), System.getenv("POSTER_MINIO_FIXTURE_SECRET"))
                .httpClient(new OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
                        .writeTimeout(5, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS).build()).build();
        if (!minio.bucketExists(io.minio.BucketExistsArgs.builder().bucket(bucket).build()))
            minio.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
    }

    private FilePosterStore files() throws Exception {
        return new FilePosterStore(Path.of("/poster-fixture", UUID.randomUUID().toString()).toString(), new ObjectMapper());
    }

    private PosterStorageService service(FilePosterStore files, String mode) {
        var service = new PosterStorageService(new RestTemplateBuilder(), "http://127.0.0.1:9000",
                System.getenv("POSTER_MINIO_FIXTURE_ACCESS"), System.getenv("POSTER_MINIO_FIXTURE_SECRET"), bucket, false);
        ReflectionTestUtils.setField(service, "fileStore", files);
        ReflectionTestUtils.setField(service, "writeMode", mode);
        ReflectionTestUtils.setField(service, "minioClient", minio);
        service.validateStorageMode();
        return service;
    }

    private MockMultipartFile upload() { return new MockMultipartFile("file", "source.jpg", "image/jpeg", bytes); }

    @Test
    void realMirrorPreservesTheMinioBytesEtagAndModificationTime() throws Exception {
        var files = files();
        String key = service(files, "mirror").storeUploadedPoster("mirror", upload());
        var origin = minio.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build());
        try (var source = minio.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build());
             var local = files.open(key)) {
            local.verify();
            assertArrayEquals(bytes, source.readAllBytes());
            assertEquals(origin.etag(), local.metadata().etag());
            assertEquals(origin.lastModified().toInstant().toEpochMilli(), local.metadata().modifiedMillis());
            assertEquals(origin.contentType(), local.metadata().contentType());
        }
    }

    @Test
    void realDefaultModeDoesNotWriteToTheCandidateFiles() throws Exception {
        var files = files();
        String key = service(files, "minio").storeUploadedPoster("legacy", upload());
        assertEquals(bytes.length, minio.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build()).size());
        assertFalse(files.exists(key));
    }

    @Test
    void filesModeMakesNoObjectInTheOldBucket() throws Exception {
        var files = files();
        String key = service(files, "files").storeUploadedPoster("files", upload());
        try (var local = files.open(key)) { local.verify(); }
        var failure = assertThrows(ErrorResponseException.class,
                () -> minio.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build()));
        assertEquals("NoSuchKey", failure.errorResponse().code());
    }
}
